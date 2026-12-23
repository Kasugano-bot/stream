package io.github.kasuganobot.stream.core.media

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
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
        val hasInvalidByteRange: Boolean = false,
        val media3CompatUrl: String? = null
    ) {
        val cacheKey: String
            get() = cacheKeyForUrl(url, byteRange)

        companion object {
            fun cacheKeyForUrl(effectiveUrl: String, byteRange: HlsByteRange?): String =
                if (byteRange != null) "$effectiveUrl#${byteRange.offset}:${byteRange.length}" else effectiveUrl
        }
    }

    data class HlsMediaSegment(
        val sequenceNumber: Long,
        val url: String,
        val durationSec: Double,
        val initMap: HlsInitSegment? = null,
        val byteRange: HlsByteRange? = null,
        val hasInvalidByteRange: Boolean = false,
        val hasUnresolvedInitMap: Boolean = false,
        val media3CompatUrl: String? = null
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
        val hasInvalidByteRange: Boolean = false,
        val hasUnresolvedInitMap: Boolean = false,
        val media3CompatUrl: String? = null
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
        val audioGroupId: String? = null,
        val media3CompatUrl: String? = null,
        val media3AudioGroupId: String? = null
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
            val audioGroupHasMuxedRendition: Map<String, Boolean> = emptyMap(),
            val definedVariables: Map<String, String> = emptyMap(),
            val hasUnresolvedVariables: Boolean = false,
            val media3DefinedVariables: Map<String, String> = emptyMap(),
            val media3AudioGroupExternalUrls: Map<String, Set<String>> = emptyMap(),
            val rfcAudioGroupExternalUrls: Map<String, Set<String>> = emptyMap(),
            val media3ExternalAudioUrls: Set<String> = emptySet(),
            val rfcExternalAudioUrls: Set<String> = emptySet(),
            val media3AudioGroupHasMuxedRendition: Map<String, Boolean> = emptyMap(),
            val rfcAudioGroupHasMuxedRendition: Map<String, Boolean> = emptyMap()
        ) : HlsParsedPlaylist {
            private val hasSeparatedAudioTables: Boolean
                get() = media3AudioGroupExternalUrls.isNotEmpty() ||
                    rfcAudioGroupExternalUrls.isNotEmpty() ||
                    media3AudioGroupHasMuxedRendition.isNotEmpty() ||
                    rfcAudioGroupHasMuxedRendition.isNotEmpty()

            val hasExternalDemuxedAudio: Boolean
                get() = if (variants.isNotEmpty()) {
                    variants.any { hasExternalDemuxedAudioFor(it) }
                } else {
                    externalAudioUrls.isNotEmpty()
                }

            fun effectiveMedia3ExternalAudioUrls(): Set<String> =
                if (hasSeparatedAudioTables) media3ExternalAudioUrls else externalAudioUrls

            fun effectiveRfcExternalAudioUrls(): Set<String> =
                if (hasSeparatedAudioTables) rfcExternalAudioUrls else externalAudioUrls

            fun externalAudioUrlsFor(variant: HlsVariantStream): Set<String> {
                if (variant.isAudioOnly) return emptySet()
                val audioGroup = variant.audioGroupId?.trim()?.takeIf { it.isNotEmpty() } ?: return emptySet()
                val groupUrls = audioGroupExternalUrls[audioGroup] ?: return emptySet()
                val result = LinkedHashSet<String>()
                for (audioUrl in groupUrls) {
                    if (!urlsEqualRfc3986(audioUrl, variant.url) &&
                        (variant.media3CompatUrl == null || !urlsEqualRfc3986(audioUrl, variant.media3CompatUrl))
                    ) {
                        result.add(audioUrl)
                    }
                }
                return result
            }

            fun media3ExternalAudioUrlsFor(variant: HlsVariantStream): Set<String> {
                if (variant.isAudioOnly) return emptySet()
                val audioGroup = (variant.media3AudioGroupId ?: variant.audioGroupId)
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
                    ?: return emptySet()
                val groupUrls = if (hasSeparatedAudioTables) {
                    media3AudioGroupExternalUrls[audioGroup]
                } else {
                    audioGroupExternalUrls[audioGroup]
                } ?: return emptySet()
                val primaryVariantUrl = variant.media3CompatUrl ?: variant.url
                val result = LinkedHashSet<String>()
                for (audioUrl in groupUrls) {
                    if (!urlsEqualRfc3986(audioUrl, primaryVariantUrl)) {
                        result.add(audioUrl)
                    }
                }
                return result
            }

            fun rfcExternalAudioUrlsFor(variant: HlsVariantStream): Set<String> {
                if (variant.isAudioOnly) return emptySet()
                val audioGroup = variant.audioGroupId?.trim()?.takeIf { it.isNotEmpty() } ?: return emptySet()
                val groupUrls = if (hasSeparatedAudioTables) {
                    rfcAudioGroupExternalUrls[audioGroup]
                } else {
                    audioGroupExternalUrls[audioGroup]
                } ?: return emptySet()
                val result = LinkedHashSet<String>()
                for (audioUrl in groupUrls) {
                    if (!urlsEqualRfc3986(audioUrl, variant.url)) {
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

            fun hasMedia3ExternalDemuxedAudioFor(variant: HlsVariantStream): Boolean {
                if (variant.isAudioOnly) return false
                val audioGroup = (variant.media3AudioGroupId ?: variant.audioGroupId)
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
                    ?: return false
                val hasMuxed = if (hasSeparatedAudioTables) {
                    media3AudioGroupHasMuxedRendition[audioGroup] == true
                } else {
                    audioGroupHasMuxedRendition[audioGroup] == true
                }
                if (hasMuxed) return false
                return media3ExternalAudioUrlsFor(variant).isNotEmpty()
            }

            fun hasRfcExternalDemuxedAudioFor(variant: HlsVariantStream): Boolean {
                if (variant.isAudioOnly) return false
                val audioGroup = variant.audioGroupId?.trim()?.takeIf { it.isNotEmpty() } ?: return false
                val hasMuxed = if (hasSeparatedAudioTables) {
                    rfcAudioGroupHasMuxedRendition[audioGroup] == true
                } else {
                    audioGroupHasMuxedRendition[audioGroup] == true
                }
                if (hasMuxed) return false
                return rfcExternalAudioUrlsFor(variant).isNotEmpty()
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
                ?: partSegments.lastOrNull { it.initMap != null }?.initMap,
            val hasUnresolvedVariables: Boolean = false,
            val hasUnresolvedInitMap: Boolean = false,
            val skippedSegments: Long = 0L,
            val hasUnverifiedDeltaSkip: Boolean = false,
            val priorSkippedSegments: List<HlsMediaSegment> = emptyList(),
            val usesDefineVariables: Boolean = false
        ) : HlsParsedPlaylist {
            val hasInitMap: Boolean
                get() = latestInitMap != null ||
                    hasUnresolvedInitMap ||
                    segments.any { it.initMap != null || it.hasUnresolvedInitMap } ||
                    partSegments.any { it.initMap != null || it.hasUnresolvedInitMap }

            fun findSegmentBySequence(sequenceNumber: Long): HlsMediaSegment? {
                segments.firstOrNull { it.sequenceNumber == sequenceNumber }?.let { return it }
                return priorSkippedSegments.firstOrNull { it.sequenceNumber == sequenceNumber }
            }
        }
    }

    private const val MAX_PRIOR_SKIPPED_HISTORY = 256
    private val VALID_DEFINE_NAME_REGEX = Regex("^[A-Za-z0-9_-]+$")
    private val VARIABLE_REFERENCE_REGEX = Regex("\\{\\$([A-Za-z0-9_-]+)\\}")

    internal fun substituteVariables(
        raw: String,
        variables: Map<String, String>
    ): Pair<String, Boolean> {
        if (!raw.contains("{\$")) return raw to false
        var unresolved = false
        val replaced = VARIABLE_REFERENCE_REGEX.replace(raw) { match ->
            val name = match.groupValues[1]
            val value = variables[name]
            if (value != null) {
                value
            } else {
                unresolved = true
                match.value
            }
        }
        return replaced to unresolved
    }

    private fun substituteAttributeValues(
        attrs: Map<String, String>,
        variables: Map<String, String>
    ): Pair<Map<String, String>, Boolean> {
        if (attrs.isEmpty()) return attrs to false
        var anyUnresolved = false
        var copied: LinkedHashMap<String, String>? = null
        for ((k, v) in attrs) {
            if (v.contains("{\$")) {
                val (replaced, unresolved) = substituteVariables(v, variables)
                if (unresolved) anyUnresolved = true
                if (replaced != v) {
                    if (copied == null) {
                        copied = LinkedHashMap(attrs)
                    }
                    copied[k] = replaced
                }
            }
        }
        return (copied ?: attrs) to anyUnresolved
    }

    internal fun isValidDefineVariableValue(value: String): Boolean {
        for (i in value.indices) {
            val code = value[i].code
            // RFC 8216bis §4.2 / §4.4.2.3 quoted-string constraints + block C0/DEL control
            // characters that HTTP/URI resolvers silently strip during URL resolution.
            if (code < 0x20 || code == 0x22 || code == 0x7F) {
                return false
            }
        }
        return true
    }

    private fun parseDefineTag(
        rawAttrList: String,
        baseUrl: String,
        inheritedVariables: Map<String, String>?,
        variables: MutableMap<String, String>,
        inheritedMedia3Variables: Map<String, String>? = null,
        media3Variables: MutableMap<String, String>? = null
    ): Boolean {
        val defineAttrs = parseAttributeList(rawAttrList)
        val hasName = defineAttrs.containsKey("NAME")
        val hasValue = defineAttrs.containsKey("VALUE")
        if (hasName || hasValue) {
            val name = defineAttrs["NAME"]?.trim()
            val rawValue = defineAttrs["VALUE"]
            if (name == null ||
                !VALID_DEFINE_NAME_REGEX.matches(name) ||
                rawValue == null
            ) {
                return false
            }
            // Match Media3 1.11.1 HlsPlaylistParser: expand previously defined variables inside VALUE
            // before validating and storing chained definitions (e.g. clip="{$prefix}42").
            val (expandedValue, unresolved) = substituteVariables(rawValue, variables)
            if (unresolved || !isValidDefineVariableValue(expandedValue)) {
                return false
            }
            variables[name] = expandedValue
            if (media3Variables != null) {
                val (m3Expanded, m3Unresolved) = substituteVariables(rawValue, media3Variables)
                media3Variables[name] = if (!m3Unresolved && isValidDefineVariableValue(m3Expanded)) {
                    m3Expanded
                } else {
                    expandedValue
                }
            }
            return true
        }
        if (defineAttrs.containsKey("QUERYPARAM")) {
            val queryParam = defineAttrs["QUERYPARAM"]?.trim()
            if (queryParam == null || !VALID_DEFINE_NAME_REGEX.matches(queryParam)) {
                return false
            }
            val rawParamValue = extractQueryParameterRaw(baseUrl, queryParam) ?: return false
            val value = percentDecodeRfc3986Strict(rawParamValue) ?: return false
            if (!isValidDefineVariableValue(value)) {
                return false
            }
            variables[queryParam] = value
            if (media3Variables != null) {
                // Media3 1.11.1 uses Android Uri.getQueryParameter(), which converts literal '+'
                // in raw query values to ' ' prior to percent-decoding. Track the Media3-compatible
                // expansion alongside canonical RFC 8216bis so shared tap matches both cleanly.
                val m3Value = if ('+' in rawParamValue) {
                    percentDecodeRfc3986Strict(rawParamValue.replace('+', ' ')) ?: value
                } else {
                    value
                }
                media3Variables[queryParam] = if (isValidDefineVariableValue(m3Value)) {
                    m3Value
                } else {
                    value
                }
            }
            return true
        }
        if (defineAttrs.containsKey("IMPORT")) {
            val importName = defineAttrs["IMPORT"]?.trim()
            if (inheritedVariables == null ||
                importName == null ||
                !VALID_DEFINE_NAME_REGEX.matches(importName)
            ) {
                return false
            }
            val value = inheritedVariables[importName] ?: return false
            if (!isValidDefineVariableValue(value)) {
                return false
            }
            variables[importName] = value
            if (media3Variables != null) {
                val m3Value = inheritedMedia3Variables?.get(importName)
                media3Variables[importName] = if (m3Value != null && isValidDefineVariableValue(m3Value)) {
                    m3Value
                } else {
                    value
                }
            }
            return true
        }
        return false
    }

    private fun extractQueryParameterRaw(baseUrl: String, paramName: String): String? {
        val trimmed = baseUrl.trim()
        if (trimmed.isEmpty() || paramName.isEmpty()) return null
        // RFC 8216bis §4.4.2.3 & RFC 3986 §3.4: extract the raw query component without
        // x-www-form-urlencoded '+' -> ' ' conversion, and percent-decode strictly once as UTF-8.
        val noFragment = trimmed.substringBefore('#')
        val qIdx = noFragment.indexOf('?')
        if (qIdx < 0 || qIdx >= noFragment.length - 1) return null
        val query = noFragment.substring(qIdx + 1)
        for (part in query.split('&')) {
            if (part.isEmpty()) continue
            val eqIdx = part.indexOf('=')
            if (eqIdx <= 0) continue
            val rawKey = part.substring(0, eqIdx)
            val decodedKey = percentDecodeRfc3986Strict(rawKey) ?: continue
            if (decodedKey == paramName) {
                return part.substring(eqIdx + 1)
            }
        }
        return null
    }

    internal fun percentDecodeRfc3986Strict(raw: String): String? {
        if ('%' !in raw) return raw
        val n = raw.length
        var out = ByteArray(n)
        var outLen = 0
        fun ensureCapacity(extra: Int) {
            if (outLen + extra > out.size) {
                out = out.copyOf(maxOf(out.size * 2, outLen + extra))
            }
        }
        var i = 0
        while (i < n) {
            val ch = raw[i]
            if (ch == '%') {
                if (i + 2 >= n) return null
                val hi = Character.digit(raw[i + 1], 16)
                val lo = Character.digit(raw[i + 2], 16)
                if (hi < 0 || lo < 0) return null
                ensureCapacity(1)
                out[outLen++] = ((hi shl 4) or lo).toByte()
                i += 3
                continue
            }
            if (ch.code < 0x80) {
                ensureCapacity(1)
                out[outLen++] = ch.code.toByte()
                i += 1
            } else {
                val endIdx = if (Character.isHighSurrogate(ch) &&
                    i + 1 < n &&
                    Character.isLowSurrogate(raw[i + 1])
                ) {
                    i + 2
                } else {
                    i + 1
                }
                val utf8 = raw.substring(i, endIdx).toByteArray(Charsets.UTF_8)
                ensureCapacity(utf8.size)
                System.arraycopy(utf8, 0, out, outLen, utf8.size)
                outLen += utf8.size
                i = endIdx
            }
        }
        return try {
            StandardCharsets.UTF_8
                .newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(out, 0, outLen))
                .toString()
        } catch (_: CharacterCodingException) {
            null
        }
    }

    internal fun percentDecodeRfc3986(raw: String): String {
        if ('%' !in raw) return raw
        val n = raw.length
        var out = ByteArray(n)
        var outLen = 0
        fun ensureCapacity(extra: Int) {
            if (outLen + extra > out.size) {
                out = out.copyOf(maxOf(out.size * 2, outLen + extra))
            }
        }
        var i = 0
        while (i < n) {
            val ch = raw[i]
            if (ch == '%' && i + 2 < n) {
                val hi = Character.digit(raw[i + 1], 16)
                val lo = Character.digit(raw[i + 2], 16)
                if (hi >= 0 && lo >= 0) {
                    ensureCapacity(1)
                    out[outLen++] = ((hi shl 4) or lo).toByte()
                    i += 3
                    continue
                }
            }
            if (ch.code < 0x80) {
                ensureCapacity(1)
                out[outLen++] = ch.code.toByte()
                i += 1
            } else {
                val endIdx = if (Character.isHighSurrogate(ch) &&
                    i + 1 < n &&
                    Character.isLowSurrogate(raw[i + 1])
                ) {
                    i + 2
                } else {
                    i + 1
                }
                val utf8 = raw.substring(i, endIdx).toByteArray(Charsets.UTF_8)
                ensureCapacity(utf8.size)
                System.arraycopy(utf8, 0, out, outLen, utf8.size)
                outLen += utf8.size
                i = endIdx
            }
        }
        return out.decodeToString(0, outLen)
    }

    fun parse(
        playlistText: String,
        baseUrl: String,
        inheritedVariables: Map<String, String> = emptyMap(),
        previousMediaPlaylist: HlsParsedPlaylist.Media? = null,
        inheritedMedia3Variables: Map<String, String> = emptyMap()
    ): HlsParsedPlaylist {
        val lines = playlistText
            .lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toList()

        val isMaster = lines.any { it.startsWith("#EXT-X-STREAM-INF:", ignoreCase = true) }
        return if (isMaster) {
            parseMaster(lines, baseUrl)
        } else {
            parseMedia(
                lines = lines,
                baseUrl = baseUrl,
                inheritedVariables = inheritedVariables,
                previousMediaPlaylist = previousMediaPlaylist,
                inheritedMedia3Variables = inheritedMedia3Variables
            )
        }
    }

    private fun resolveMedia3CompatUrlIfDistinct(
        rawTemplate: String,
        baseUrl: String,
        canonicalUrl: String,
        media3Variables: Map<String, String>,
        hasDistinctMedia3Vars: Boolean
    ): String? {
        if (!hasDistinctMedia3Vars || !rawTemplate.contains("{\$")) return null
        val (m3Expanded, m3Unresolved) = substituteVariables(rawTemplate, media3Variables)
        if (m3Unresolved) return null
        val m3Resolved = resolveUrl(baseUrl, m3Expanded)
        return if (m3Resolved != canonicalUrl) m3Resolved else null
    }

    private fun parseMaster(lines: List<String>, baseUrl: String): HlsParsedPlaylist.Master {
        val variants = ArrayList<HlsVariantStream>()
        val audioGroupUris = LinkedHashMap<String, MutableSet<String>>()
        val media3AudioGroupUris = LinkedHashMap<String, MutableSet<String>>()
        val rfcAudioGroupUris = LinkedHashMap<String, MutableSet<String>>()
        val audioGroupHasMuxed = LinkedHashMap<String, Boolean>()
        val media3AudioGroupHasMuxed = LinkedHashMap<String, Boolean>()
        val rfcAudioGroupHasMuxed = LinkedHashMap<String, Boolean>()
        val variables = LinkedHashMap<String, String>()
        val media3Variables = LinkedHashMap<String, String>()
        var hasDistinctMedia3Vars = false
        var hasUnresolvedVariables = false
        var pendingAttrs: Map<String, String>? = null
        var pendingMedia3Attrs: Map<String, String>? = null

        for (line in lines) {
            if (line.startsWith("#EXT-X-DEFINE:", ignoreCase = true)) {
                if (!parseDefineTag(
                        rawAttrList = line.substringAfter(':'),
                        baseUrl = baseUrl,
                        inheritedVariables = null,
                        variables = variables,
                        inheritedMedia3Variables = null,
                        media3Variables = media3Variables
                    )
                ) {
                    hasUnresolvedVariables = true
                } else if (!hasDistinctMedia3Vars && media3Variables != variables) {
                    hasDistinctMedia3Vars = true
                }
            } else if (line.startsWith("#EXT-X-MEDIA:", ignoreCase = true)) {
                val rawMediaAttrs = parseAttributeList(line.substringAfter(':'))
                val (mediaAttrs, unresolved) = substituteAttributeValues(rawMediaAttrs, variables)
                if (unresolved) hasUnresolvedVariables = true
                val rawUriTemplate = rawMediaAttrs["URI"]
                val uriUnresolved = rawUriTemplate?.let { substituteVariables(it, variables).second } == true
                val type = mediaAttrs["TYPE"]?.trim()
                val groupId = mediaAttrs["GROUP-ID"]?.trim()
                val rawUri = mediaAttrs["URI"]?.trim()
                if (type.equals("AUDIO", ignoreCase = true) && !groupId.isNullOrEmpty()) {
                    // RFC 8216 §4.2: GROUP-ID / AUDIO quoted-string identifiers are case-sensitive.
                    if (!rawUri.isNullOrEmpty()) {
                        if (!uriUnresolved) {
                            val resolvedAudioUrl = resolveUrl(baseUrl, rawUri)
                            audioGroupUris.getOrPut(groupId) { LinkedHashSet() }.add(resolvedAudioUrl)
                            rfcAudioGroupUris.getOrPut(groupId) { LinkedHashSet() }.add(resolvedAudioUrl)
                        }
                    } else if (!rawMediaAttrs.containsKey("URI")) {
                        // RFC 8216 §4.3.4.2.1: omitting URI on EXT-X-MEDIA:TYPE=AUDIO declares
                        // that this audio rendition is muxed directly inside the variant's segments.
                        audioGroupHasMuxed[groupId] = true
                        rfcAudioGroupHasMuxed[groupId] = true
                    }
                }
                val m3MediaAttrs = if (hasDistinctMedia3Vars) {
                    substituteAttributeValues(rawMediaAttrs, media3Variables).first
                } else {
                    mediaAttrs
                }
                val m3UriUnresolved = if (hasDistinctMedia3Vars) {
                    rawUriTemplate?.let { substituteVariables(it, media3Variables).second } == true
                } else {
                    uriUnresolved
                }
                val m3Type = m3MediaAttrs["TYPE"]?.trim()
                val m3GroupId = m3MediaAttrs["GROUP-ID"]?.trim()
                val m3RawUri = m3MediaAttrs["URI"]?.trim()
                if (m3Type.equals("AUDIO", ignoreCase = true) && !m3GroupId.isNullOrEmpty()) {
                    if (!m3RawUri.isNullOrEmpty()) {
                        if (!m3UriUnresolved) {
                            val m3ResolvedAudioUrl = resolveUrl(baseUrl, m3RawUri)
                            media3AudioGroupUris.getOrPut(m3GroupId) { LinkedHashSet() }.add(m3ResolvedAudioUrl)
                        }
                    } else if (!rawMediaAttrs.containsKey("URI")) {
                        media3AudioGroupHasMuxed[m3GroupId] = true
                    }
                }
            } else if (line.startsWith("#EXT-X-STREAM-INF:", ignoreCase = true)) {
                val rawStreamAttrs = parseAttributeList(line.substringAfter(':'))
                val (streamAttrs, unresolved) = substituteAttributeValues(rawStreamAttrs, variables)
                if (unresolved) hasUnresolvedVariables = true
                pendingAttrs = streamAttrs
                pendingMedia3Attrs = if (hasDistinctMedia3Vars) {
                    substituteAttributeValues(rawStreamAttrs, media3Variables).first
                } else {
                    streamAttrs
                }
            } else if (!line.startsWith("#")) {
                val attrs = pendingAttrs
                if (attrs != null) {
                    val m3Attrs = pendingMedia3Attrs ?: attrs
                    val (expandedLine, unresolved) = substituteVariables(line, variables)
                    if (unresolved) {
                        hasUnresolvedVariables = true
                    } else {
                        val bw = attrs["AVERAGE-BANDWIDTH"]?.toLongOrNull()
                            ?: attrs["BANDWIDTH"]?.toLongOrNull()
                            ?: 0L
                        val resolvedVariantUrl = resolveUrl(baseUrl, expandedLine)
                        val media3CompatVariantUrl = resolveMedia3CompatUrlIfDistinct(
                            rawTemplate = line,
                            baseUrl = baseUrl,
                            canonicalUrl = resolvedVariantUrl,
                            media3Variables = media3Variables,
                            hasDistinctMedia3Vars = hasDistinctMedia3Vars
                        )
                        val rfcAudioGroup = attrs["AUDIO"]
                        val m3AudioGroup = m3Attrs["AUDIO"]
                        variants.add(
                            HlsVariantStream(
                                url = resolvedVariantUrl,
                                bandwidth = bw,
                                resolution = attrs["RESOLUTION"],
                                codecs = attrs["CODECS"],
                                videoGroupId = attrs["VIDEO"],
                                audioGroupId = rfcAudioGroup,
                                media3CompatUrl = media3CompatVariantUrl,
                                media3AudioGroupId = m3AudioGroup?.takeIf { it != rfcAudioGroup }
                            )
                        )
                    }
                    pendingAttrs = null
                    pendingMedia3Attrs = null
                }
            }
        }

        val referencedExternalAudioUrls = LinkedHashSet<String>()
        val referencedMedia3ExternalAudioUrls = LinkedHashSet<String>()
        val referencedRfcExternalAudioUrls = LinkedHashSet<String>()
        for (variant in variants) {
            if (variant.isAudioOnly) continue
            val rfcAudioGroup = variant.audioGroupId?.trim()?.takeIf { it.isNotEmpty() }
            if (rfcAudioGroup != null) {
                audioGroupUris[rfcAudioGroup]?.let { groupUrls ->
                    for (audioUrl in groupUrls) {
                        if (!urlsEqualRfc3986(audioUrl, variant.url) &&
                            (variant.media3CompatUrl == null || !urlsEqualRfc3986(audioUrl, variant.media3CompatUrl))
                        ) {
                            referencedExternalAudioUrls.add(audioUrl)
                        }
                    }
                }
                rfcAudioGroupUris[rfcAudioGroup]?.let { groupUrls ->
                    for (audioUrl in groupUrls) {
                        if (!urlsEqualRfc3986(audioUrl, variant.url)) {
                            referencedRfcExternalAudioUrls.add(audioUrl)
                        }
                    }
                }
            }
            val m3AudioGroup = (variant.media3AudioGroupId ?: variant.audioGroupId)
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
            if (m3AudioGroup != null) {
                val primaryVariantUrl = variant.media3CompatUrl ?: variant.url
                media3AudioGroupUris[m3AudioGroup]?.let { groupUrls ->
                    for (audioUrl in groupUrls) {
                        if (!urlsEqualRfc3986(audioUrl, primaryVariantUrl)) {
                            referencedMedia3ExternalAudioUrls.add(audioUrl)
                        }
                    }
                }
            }
        }

        return HlsParsedPlaylist.Master(
            baseUrl = baseUrl,
            variants = variants,
            externalAudioUrls = referencedExternalAudioUrls,
            audioGroupExternalUrls = audioGroupUris.mapValues { it.value.toSet() },
            audioGroupHasMuxedRendition = audioGroupHasMuxed.toMap(),
            definedVariables = variables.toMap(),
            hasUnresolvedVariables = hasUnresolvedVariables,
            media3DefinedVariables = if (hasDistinctMedia3Vars) media3Variables.toMap() else emptyMap(),
            media3AudioGroupExternalUrls = media3AudioGroupUris.mapValues { it.value.toSet() },
            rfcAudioGroupExternalUrls = rfcAudioGroupUris.mapValues { it.value.toSet() },
            media3ExternalAudioUrls = referencedMedia3ExternalAudioUrls,
            rfcExternalAudioUrls = referencedRfcExternalAudioUrls,
            media3AudioGroupHasMuxedRendition = media3AudioGroupHasMuxed.toMap(),
            rfcAudioGroupHasMuxedRendition = rfcAudioGroupHasMuxed.toMap()
        )
    }

    private fun parseMedia(
        lines: List<String>,
        baseUrl: String,
        inheritedVariables: Map<String, String> = emptyMap(),
        previousMediaPlaylist: HlsParsedPlaylist.Media? = null,
        inheritedMedia3Variables: Map<String, String> = emptyMap()
    ): HlsParsedPlaylist.Media {
        var targetDurationSec = 4.0
        var mediaSequence = 0L
        var isEndList = false
        var currentInitMap: HlsInitSegment? = null
        var currentInitMapUnresolved = false
        var anyUnresolvedInitMap = false
        var sawInitMapTag = false
        val variables = LinkedHashMap<String, String>()
        val media3Variables = LinkedHashMap<String, String>()
        var hasDistinctMedia3Vars = inheritedMedia3Variables.isNotEmpty() &&
            inheritedMedia3Variables != inheritedVariables
        var hasUnresolvedVariables = false
        var usesDefineVariables = false
        var skippedSegments = 0L
        var sawSkipTag = false
        var hasUnverifiedDeltaSkip = false
        var priorSkippedSegments: List<HlsMediaSegment> = emptyList()

        var pendingExtInfDuration: Double? = null
        var pendingByteRangeSpec: String? = null
        var lastSegmentRangeUri: String? = null
        var lastSegmentRangeEnd: Long? = null
        var lastPartRangeUri: String? = null
        var lastPartRangeEnd: Long? = null
        var currentPartIndex = 0
        var segmentOrdinal = 0L

        val segments = ArrayList<HlsMediaSegment>()
        val partSegments = ArrayList<HlsPartSegment>()

        for (line in lines) {
            when {
                line.startsWith("#EXT-X-DEFINE:", ignoreCase = true) -> {
                    usesDefineVariables = true
                    if (!parseDefineTag(
                            rawAttrList = line.substringAfter(':'),
                            baseUrl = baseUrl,
                            inheritedVariables = inheritedVariables,
                            variables = variables,
                            inheritedMedia3Variables = inheritedMedia3Variables.ifEmpty { null },
                            media3Variables = media3Variables
                        )
                    ) {
                        hasUnresolvedVariables = true
                    } else if (!hasDistinctMedia3Vars && media3Variables != variables) {
                        hasDistinctMedia3Vars = true
                    }
                }

                line.startsWith("#EXT-X-TARGETDURATION:", ignoreCase = true) -> {
                    targetDurationSec = line.substringAfter(':').trim().toDoubleOrNull()
                        ?.coerceAtLeast(0.5) ?: targetDurationSec
                }

                line.startsWith("#EXT-X-MEDIA-SEQUENCE:", ignoreCase = true) -> {
                    val parsedSeq = line.substringAfter(':').trim().toLongOrNull()
                    if (parsedSeq != null) {
                        if (sawSkipTag) {
                            hasUnverifiedDeltaSkip = true
                            priorSkippedSegments = emptyList()
                        }
                        mediaSequence = parsedSeq
                    }
                }

                line.startsWith("#EXT-X-SKIP:", ignoreCase = true) ||
                    line.equals("#EXT-X-SKIP", ignoreCase = true) -> {
                    val rawAttrPart = if (':' in line) line.substringAfter(':') else ""
                    val rawAttrs = parseAttributeList(rawAttrPart)
                    val (attrs, unresolved) = substituteAttributeValues(rawAttrs, variables)
                    if (unresolved) {
                        hasUnresolvedVariables = true
                        hasUnverifiedDeltaSkip = true
                    }
                    val parsedSkipped = attrs["SKIPPED-SEGMENTS"]?.trim()?.let(::parseStrictAsciiDigitsLong)
                    val misplacedOrDuplicate = sawSkipTag ||
                        segments.isNotEmpty() ||
                        partSegments.isNotEmpty() ||
                        pendingExtInfDuration != null ||
                        pendingByteRangeSpec != null
                    sawSkipTag = true
                    if (misplacedOrDuplicate || parsedSkipped == null || unresolved) {
                        hasUnverifiedDeltaSkip = true
                        priorSkippedSegments = emptyList()
                        if (!misplacedOrDuplicate &&
                            parsedSkipped != null &&
                            parsedSkipped > 0L &&
                            mediaSequence <= Long.MAX_VALUE - parsedSkipped
                        ) {
                            skippedSegments = parsedSkipped
                            segmentOrdinal += parsedSkipped
                        }
                    } else {
                        skippedSegments = parsedSkipped
                        if (parsedSkipped > 0L) {
                            if (mediaSequence > Long.MAX_VALUE - parsedSkipped) {
                                hasUnverifiedDeltaSkip = true
                                priorSkippedSegments = emptyList()
                            } else {
                                segmentOrdinal += parsedSkipped
                                if (parsedSkipped > MAX_PRIOR_SKIPPED_HISTORY.toLong()) {
                                    hasUnverifiedDeltaSkip = true
                                    priorSkippedSegments = emptyList()
                                } else {
                                    val lastSkippedSeq = mediaSequence + parsedSkipped - 1L
                                    val prev = previousMediaPlaylist
                                    val skippedMap = if (prev != null && !prev.hasUnverifiedDeltaSkip) {
                                        LinkedHashMap<Long, HlsMediaSegment>(parsedSkipped.toInt()).also { map ->
                                            for (s in prev.priorSkippedSegments) {
                                                if (s.sequenceNumber in mediaSequence..lastSkippedSeq) {
                                                    map[s.sequenceNumber] = s
                                                }
                                            }
                                            for (s in prev.segments) {
                                                if (s.sequenceNumber in mediaSequence..lastSkippedSeq) {
                                                    map[s.sequenceNumber] = s
                                                }
                                            }
                                        }
                                    } else {
                                        null
                                    }
                                    val lastSkippedSeg = skippedMap?.get(lastSkippedSeq)
                                    if (skippedMap != null &&
                                        skippedMap.size.toLong() == parsedSkipped &&
                                        lastSkippedSeg != null
                                    ) {
                                        if (lastSkippedSeg.initMap != null ||
                                            lastSkippedSeg.hasUnresolvedInitMap ||
                                            !sawInitMapTag
                                        ) {
                                            currentInitMap = lastSkippedSeg.initMap
                                            currentInitMapUnresolved = lastSkippedSeg.hasUnresolvedInitMap
                                            if (lastSkippedSeg.hasUnresolvedInitMap) {
                                                anyUnresolvedInitMap = true
                                            }
                                        }
                                        if (lastSkippedSeg.byteRange != null && !lastSkippedSeg.hasInvalidByteRange) {
                                            lastSegmentRangeUri = lastSkippedSeg.url
                                            lastSegmentRangeEnd = if (
                                                lastSkippedSeg.byteRange.offset <=
                                                Long.MAX_VALUE - lastSkippedSeg.byteRange.length
                                            ) {
                                                lastSkippedSeg.byteRange.offset + lastSkippedSeg.byteRange.length
                                            } else {
                                                null
                                            }
                                        } else {
                                            lastSegmentRangeUri = null
                                            lastSegmentRangeEnd = null
                                        }
                                        val orderedHistory = ArrayList<HlsMediaSegment>(skippedMap.size)
                                        var seqCursor = mediaSequence
                                        while (seqCursor <= lastSkippedSeq) {
                                            orderedHistory.add(skippedMap.getValue(seqCursor))
                                            if (seqCursor == lastSkippedSeq) break
                                            seqCursor += 1L
                                        }
                                        priorSkippedSegments = orderedHistory
                                    } else {
                                        hasUnverifiedDeltaSkip = true
                                        priorSkippedSegments = emptyList()
                                    }
                                }
                            }
                        }
                    }
                }

                line.startsWith("#EXT-X-ENDLIST", ignoreCase = true) -> {
                    isEndList = true
                }

                line.startsWith("#EXT-X-MAP:", ignoreCase = true) -> {
                    sawInitMapTag = true
                    val rawAttrs = parseAttributeList(line.substringAfter(':'))
                    val (attrs, unresolved) = substituteAttributeValues(rawAttrs, variables)
                    if (unresolved) hasUnresolvedVariables = true
                    val rawUriTemplate = rawAttrs["URI"]
                    val uriUnresolved = rawUriTemplate?.let { substituteVariables(it, variables).second } == true
                    val rawUri = attrs["URI"]
                    if (uriUnresolved || rawUri.isNullOrBlank()) {
                        currentInitMap = null
                        currentInitMapUnresolved = true
                        anyUnresolvedInitMap = true
                        if (uriUnresolved) hasUnresolvedVariables = true
                    } else {
                        val resolvedMapUrl = resolveUrl(baseUrl, rawUri)
                        val hasByteRangeAttr = attrs.containsKey("BYTERANGE")
                        val byteRangeUnresolved =
                            rawAttrs["BYTERANGE"]?.let { substituteVariables(it, variables).second } == true
                        val mapRange = if (hasByteRangeAttr && !byteRangeUnresolved) {
                            // RFC 8216 §4.3.2.5: if @offset is omitted on EXT-X-MAP, sub-range starts at 0.
                            parseByteRangeSpec(attrs["BYTERANGE"].orEmpty(), defaultOffset = 0L)
                        } else {
                            null
                        }
                        val mapInvalidRange = hasByteRangeAttr && (byteRangeUnresolved || mapRange == null)
                        val media3CompatMapUrl = if (!mapInvalidRange && rawUriTemplate != null) {
                            resolveMedia3CompatUrlIfDistinct(
                                rawTemplate = rawUriTemplate,
                                baseUrl = baseUrl,
                                canonicalUrl = resolvedMapUrl,
                                media3Variables = media3Variables,
                                hasDistinctMedia3Vars = hasDistinctMedia3Vars
                            )
                        } else {
                            null
                        }
                        currentInitMap = HlsInitSegment(
                            url = resolvedMapUrl,
                            byteRange = mapRange,
                            hasInvalidByteRange = mapInvalidRange,
                            media3CompatUrl = media3CompatMapUrl
                        )
                        if (mapInvalidRange) {
                            currentInitMapUnresolved = true
                            anyUnresolvedInitMap = true
                        } else {
                            currentInitMapUnresolved = false
                        }
                    }
                }

                line.startsWith("#EXT-X-PART:", ignoreCase = true) -> {
                    val rawAttrs = parseAttributeList(line.substringAfter(':'))
                    val (attrs, unresolved) = substituteAttributeValues(rawAttrs, variables)
                    if (unresolved) hasUnresolvedVariables = true
                    val rawUriTemplate = rawAttrs["URI"]
                    val uriUnresolved = rawUriTemplate?.let { substituteVariables(it, variables).second } == true
                    val rawUri = attrs["URI"]
                    if (uriUnresolved) {
                        lastPartRangeUri = null
                        lastPartRangeEnd = null
                        currentPartIndex += 1
                    } else if (!rawUri.isNullOrBlank()) {
                        val resolvedPartUrl = resolveUrl(baseUrl, rawUri)
                        val media3CompatPartUrl = rawUriTemplate?.let {
                            resolveMedia3CompatUrlIfDistinct(
                                rawTemplate = it,
                                baseUrl = baseUrl,
                                canonicalUrl = resolvedPartUrl,
                                media3Variables = media3Variables,
                                hasDistinctMedia3Vars = hasDistinctMedia3Vars
                            )
                        }
                        val dur = attrs["DURATION"]?.trim()?.toDoubleOrNull()?.coerceAtLeast(0.0) ?: 0.5
                        val indep = attrs["INDEPENDENT"].equals("YES", ignoreCase = true)
                        val hasByteRangeAttr = attrs.containsKey("BYTERANGE")
                        val partRange: HlsByteRange?
                        val partInvalidRange: Boolean
                        if (hasByteRangeAttr) {
                            // RFC 8216bis §4.4.4.9: omitted @offset is valid ONLY when the previous
                            // partial segment is a sub-range of the exact same resolved URI.
                            val defaultOffset = if (lastPartRangeUri != null &&
                                lastPartRangeUri == resolvedPartUrl
                            ) {
                                lastPartRangeEnd
                            } else {
                                null
                            }
                            val parsed = parseByteRangeSpec(attrs["BYTERANGE"].orEmpty(), defaultOffset)
                            if (parsed != null) {
                                partRange = parsed
                                partInvalidRange = false
                                lastPartRangeUri = resolvedPartUrl
                                lastPartRangeEnd = if (parsed.offset <= Long.MAX_VALUE - parsed.length) {
                                    parsed.offset + parsed.length
                                } else {
                                    null
                                }
                            } else {
                                partRange = null
                                partInvalidRange = true
                                lastPartRangeUri = null
                                lastPartRangeEnd = null
                            }
                        } else {
                            partRange = null
                            partInvalidRange = false
                            lastPartRangeUri = null
                            lastPartRangeEnd = null
                        }
                        val parentSeq = mediaSequence + segmentOrdinal
                        partSegments.add(
                            HlsPartSegment(
                                parentSequenceNumber = parentSeq,
                                partIndex = currentPartIndex,
                                url = resolvedPartUrl,
                                durationSec = dur,
                                independent = indep,
                                isPreloadHint = false,
                                initMap = currentInitMap,
                                byteRange = partRange,
                                hasInvalidByteRange = partInvalidRange,
                                hasUnresolvedInitMap = currentInitMapUnresolved,
                                media3CompatUrl = media3CompatPartUrl
                            )
                        )
                        currentPartIndex += 1
                    }
                }

                line.startsWith("#EXT-X-PRELOAD-HINT:", ignoreCase = true) -> {
                    val rawAttrs = parseAttributeList(line.substringAfter(':'))
                    val (attrs, unresolved) = substituteAttributeValues(rawAttrs, variables)
                    if (unresolved) hasUnresolvedVariables = true
                    val rawUriTemplate = rawAttrs["URI"]
                    val uriUnresolved = rawUriTemplate?.let { substituteVariables(it, variables).second } == true
                    val hintType = attrs["TYPE"]?.trim()
                    val rawUri = attrs["URI"]
                    if (!uriUnresolved && hintType.equals("PART", ignoreCase = true) && !rawUri.isNullOrBlank()) {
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
                            val resolvedHintUrl = resolveUrl(baseUrl, rawUri)
                            val media3CompatHintUrl = rawUriTemplate?.let {
                                resolveMedia3CompatUrlIfDistinct(
                                    rawTemplate = it,
                                    baseUrl = baseUrl,
                                    canonicalUrl = resolvedHintUrl,
                                    media3Variables = media3Variables,
                                    hasDistinctMedia3Vars = hasDistinctMedia3Vars
                                )
                            }
                            val parentSeq = mediaSequence + segmentOrdinal
                            partSegments.add(
                                HlsPartSegment(
                                    parentSequenceNumber = parentSeq,
                                    partIndex = currentPartIndex,
                                    url = resolvedHintUrl,
                                    durationSec = 0.0,
                                    independent = attrs["INDEPENDENT"].equals("YES", ignoreCase = true),
                                    isPreloadHint = true,
                                    initMap = currentInitMap,
                                    byteRange = hintRange,
                                    hasUnresolvedInitMap = currentInitMapUnresolved,
                                    media3CompatUrl = media3CompatHintUrl
                                )
                            )
                            currentPartIndex += 1
                        }
                    }
                }

                line.startsWith("#EXT-X-BYTERANGE:", ignoreCase = true) ||
                    line.equals("#EXT-X-BYTERANGE", ignoreCase = true) -> {
                    // Defer parsing until the segment URI line so implicit @offset can verify exact
                    // same-URI binding per RFC 8216 §4.3.2.2.
                    val rawRange = if (':' in line) line.substringAfter(':').trim() else ""
                    val (expandedRange, unresolved) = substituteVariables(rawRange, variables)
                    if (unresolved) hasUnresolvedVariables = true
                    pendingByteRangeSpec = expandedRange
                }

                line.startsWith("#EXTINF:", ignoreCase = true) -> {
                    val rawDur = line.substringAfter(':').substringBefore(',').trim()
                    pendingExtInfDuration = rawDur.toDoubleOrNull()?.coerceAtLeast(0.0) ?: 0.0
                }

                !line.startsWith("#") -> {
                    val dur = pendingExtInfDuration ?: targetDurationSec
                    val seq = mediaSequence + segmentOrdinal
                    segmentOrdinal += 1L
                    val (expandedLine, unresolved) = substituteVariables(line, variables)
                    if (unresolved) {
                        hasUnresolvedVariables = true
                        pendingExtInfDuration = null
                        pendingByteRangeSpec = null
                        lastSegmentRangeUri = null
                        lastSegmentRangeEnd = null
                        currentPartIndex = 0
                    } else {
                        val resolvedSegUrl = resolveUrl(baseUrl, expandedLine)
                        val media3CompatSegUrl = resolveMedia3CompatUrlIfDistinct(
                            rawTemplate = line,
                            baseUrl = baseUrl,
                            canonicalUrl = resolvedSegUrl,
                            media3Variables = media3Variables,
                            hasDistinctMedia3Vars = hasDistinctMedia3Vars
                        )
                        val segByteRange: HlsByteRange?
                        val segInvalidRange: Boolean
                        val rawSpec = pendingByteRangeSpec
                        if (rawSpec != null) {
                            val defaultOffset = if (lastSegmentRangeUri != null &&
                                lastSegmentRangeUri == resolvedSegUrl
                            ) {
                                lastSegmentRangeEnd
                            } else {
                                null
                            }
                            val parsed = parseByteRangeSpec(rawSpec, defaultOffset)
                            if (parsed != null) {
                                segByteRange = parsed
                                segInvalidRange = false
                                lastSegmentRangeUri = resolvedSegUrl
                                lastSegmentRangeEnd = if (parsed.offset <= Long.MAX_VALUE - parsed.length) {
                                    parsed.offset + parsed.length
                                } else {
                                    null
                                }
                            } else {
                                segByteRange = null
                                segInvalidRange = true
                                lastSegmentRangeUri = null
                                lastSegmentRangeEnd = null
                            }
                        } else {
                            segByteRange = null
                            segInvalidRange = false
                            // A non-ranged segment must NOT seed subsequent implicit sub-ranges.
                            lastSegmentRangeUri = null
                            lastSegmentRangeEnd = null
                        }
                        segments.add(
                            HlsMediaSegment(
                                sequenceNumber = seq,
                                url = resolvedSegUrl,
                                durationSec = dur,
                                initMap = currentInitMap,
                                byteRange = segByteRange,
                                hasInvalidByteRange = segInvalidRange,
                                hasUnresolvedInitMap = currentInitMapUnresolved,
                                media3CompatUrl = media3CompatSegUrl
                            )
                        )
                        pendingExtInfDuration = null
                        pendingByteRangeSpec = null
                        currentPartIndex = 0
                    }
                }
            }
        }

        val resolvedLatestInitMap = if (currentInitMapUnresolved && currentInitMap == null) {
            null
        } else {
            currentInitMap
                ?: segments.lastOrNull { it.initMap != null }?.initMap
                ?: partSegments.lastOrNull { it.initMap != null }?.initMap
        }

        return HlsParsedPlaylist.Media(
            baseUrl = baseUrl,
            targetDurationSec = targetDurationSec,
            mediaSequence = mediaSequence,
            isEndList = isEndList,
            segments = segments,
            partSegments = partSegments,
            latestInitMap = resolvedLatestInitMap,
            hasUnresolvedVariables = hasUnresolvedVariables,
            hasUnresolvedInitMap = anyUnresolvedInitMap || currentInitMapUnresolved,
            skippedSegments = skippedSegments,
            hasUnverifiedDeltaSkip = hasUnverifiedDeltaSkip,
            priorSkippedSegments = priorSkippedSegments,
            usesDefineVariables = usesDefineVariables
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

    private val TRANSIENT_LL_HLS_QUERY_KEYS = setOf("_hls_msn", "_hls_part", "_hls_skip")
    private val EPHEMERAL_AUTH_QUERY_KEYS = setOf(
        "token", "auth_token", "access_token", "auth_key", "auth",
        "sig", "sign", "signature", "hmac",
        "txsecret", "txtime", "wssecret", "wstime", "wsabstime", "wsiphost",
        "expires", "expire", "exp",
        "hdntl", "hdnts",
        "x-amz-signature", "x-amz-credential", "x-amz-date", "x-amz-expires",
        "x-amz-security-token", "x-amz-signedheaders", "x-amz-algorithm",
        "nonce", "policy"
    )

    private fun isEphemeralQueryKey(rawKey: String): Boolean {
        val lower = rawKey.lowercase(Locale.ROOT)
        return lower in EPHEMERAL_AUTH_QUERY_KEYS || lower.startsWith("_hls_")
    }

    /**
     * RFC 3986 URI equality: case-insensitive scheme and host with default-port normalization
     * (`http:80`, `https:443`), while keeping path, query, fragment, and userinfo strictly
     * case-sensitive.
     */
    fun urlsEqualRfc3986(first: String, second: String): Boolean {
        val a = first.trim()
        val b = second.trim()
        if (a == b) return true
        val parsedA = a.toHttpUrlOrNull()
        val parsedB = b.toHttpUrlOrNull()
        if (parsedA != null && parsedB != null) {
            return parsedA.scheme == parsedB.scheme &&
                parsedA.host == parsedB.host &&
                parsedA.port == parsedB.port &&
                parsedA.encodedUsername == parsedB.encodedUsername &&
                parsedA.encodedPassword == parsedB.encodedPassword &&
                parsedA.encodedPath == parsedB.encodedPath &&
                parsedA.encodedQuery == parsedB.encodedQuery &&
                parsedA.encodedFragment == parsedB.encodedFragment
        }
        return canonicalizeFallbackRfc3986(a) == canonicalizeFallbackRfc3986(b)
    }

    private fun canonicalizeFallbackRfc3986(url: String): String {
        val schemeIdx = url.indexOf("://")
        if (schemeIdx < 0) return url
        val scheme = url.substring(0, schemeIdx).lowercase(Locale.ROOT)
        val afterScheme = schemeIdx + 3
        val pathIdx = url.indexOfAny(charArrayOf('/', '?', '#'), startIndex = afterScheme)
        val rawAuthority = if (pathIdx >= 0) url.substring(afterScheme, pathIdx) else url.substring(afterScheme)
        val rest = if (pathIdx >= 0) url.substring(pathIdx) else ""
        val atIdx = rawAuthority.lastIndexOf('@')
        val userInfoPrefix = if (atIdx >= 0) rawAuthority.substring(0, atIdx + 1) else ""
        val hostPort = if (atIdx >= 0) rawAuthority.substring(atIdx + 1) else rawAuthority
        val normalizedHostPort = normalizeFallbackHostPort(scheme, hostPort)
        return "$scheme://$userInfoPrefix$normalizedHostPort$rest"
    }

    private fun normalizeFallbackHostPort(scheme: String, hostPort: String): String {
        if (hostPort.isEmpty()) return ""
        val defaultPort = when (scheme) {
            "https" -> "443"
            "http" -> "80"
            else -> null
        }
        if (hostPort.startsWith('[')) {
            val closeBracket = hostPort.indexOf(']')
            if (closeBracket > 0) {
                val host = hostPort.substring(0, closeBracket + 1).lowercase(Locale.ROOT)
                val portPart = hostPort.substring(closeBracket + 1)
                return if (defaultPort != null && portPart == ":$defaultPort") host else "$host$portPart"
            }
        }
        val colonIdx = hostPort.lastIndexOf(':')
        return if (colonIdx > 0) {
            val host = hostPort.substring(0, colonIdx).lowercase(Locale.ROOT)
            val port = hostPort.substring(colonIdx + 1)
            if (defaultPort != null && port == defaultPort) host else "$host:$port"
        } else {
            hostPort.lowercase(Locale.ROOT)
        }
    }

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
     * `_HLS_skip`) while preserving scheme, authority, path, and raw percent-encoded structural
     * query parameters (`+` vs `%20` stay strictly distinct!).
     */
    fun normalizePlaylistScopeUrl(rawUrl: String): String {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return ""
        val parsed = trimmed.toHttpUrlOrNull()
        if (parsed != null) {
            val builder = parsed.newBuilder().fragment(null)
            val rawQuery = parsed.encodedQuery
            if (!rawQuery.isNullOrEmpty()) {
                val kept = filterNonTransientLlHlsEncodedQuery(rawQuery)
                builder.encodedQuery(kept.ifEmpty { null })
            }
            return builder.build().toString()
        }
        val noFragment = trimmed.substringBefore('#')
        val qIdx = noFragment.indexOf('?')
        if (qIdx < 0) return canonicalizeFallbackRfc3986(noFragment)
        val head = canonicalizeFallbackRfc3986(noFragment.substring(0, qIdx))
        val kept = filterNonTransientLlHlsEncodedQuery(noFragment.substring(qIdx + 1))
        return if (kept.isNotEmpty()) "$head?$kept" else head
    }

    private fun isTransientLlHlsQueryKey(rawKey: String): Boolean {
        val lowerRaw = rawKey.lowercase(Locale.ROOT)
        if (lowerRaw in TRANSIENT_LL_HLS_QUERY_KEYS) return true
        if ('%' in rawKey) {
            val decoded = percentDecodeRfc3986Strict(rawKey) ?: return false
            if (decoded.lowercase(Locale.ROOT) in TRANSIENT_LL_HLS_QUERY_KEYS) return true
        }
        return false
    }

    private fun filterNonTransientLlHlsEncodedQuery(encodedQuery: String?): String {
        if (encodedQuery.isNullOrEmpty()) return ""
        val parts = encodedQuery.split('&')
        val kept = ArrayList<String>(parts.size)
        for (part in parts) {
            if (part.isEmpty()) continue
            val eqIdx = part.indexOf('=')
            val rawKey = if (eqIdx >= 0) part.substring(0, eqIdx) else part
            if (!isTransientLlHlsQueryKey(rawKey)) {
                kept.add(part)
            }
        }
        return kept.joinToString("&")
    }

    /**
     * Removes `_HLS_skip` (case-insensitive and percent-encoded forms) from [rawUrl] while
     * preserving all other query parameters (auth tokens, structural queries, and raw `+` vs `%20`).
     */
    fun stripHlsSkipQueryParam(rawUrl: String): String {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return ""
        val parsed = trimmed.toHttpUrlOrNull()
        if (parsed != null) {
            val rawQuery = parsed.encodedQuery ?: return trimmed
            val kept = filterOutEncodedQueryKey(rawQuery, "_hls_skip")
            if (kept == rawQuery) return trimmed
            return parsed.newBuilder()
                .encodedQuery(kept.ifEmpty { null })
                .build()
                .toString()
        }
        val hashIdx = trimmed.indexOf('#')
        val fragment = if (hashIdx >= 0) trimmed.substring(hashIdx) else ""
        val noFragment = if (hashIdx >= 0) trimmed.substring(0, hashIdx) else trimmed
        val qIdx = noFragment.indexOf('?')
        if (qIdx < 0) return trimmed
        val head = noFragment.substring(0, qIdx)
        val rawQuery = noFragment.substring(qIdx + 1)
        val kept = filterOutEncodedQueryKey(rawQuery, "_hls_skip")
        if (kept == rawQuery) return trimmed
        return if (kept.isNotEmpty()) "$head?$kept$fragment" else "$head$fragment"
    }

    private fun isMatchingEncodedQueryKey(rawKey: String, lowerTargetKey: String): Boolean {
        if (rawKey.lowercase(Locale.ROOT) == lowerTargetKey) return true
        if ('%' in rawKey) {
            val decoded = percentDecodeRfc3986Strict(rawKey) ?: return false
            if (decoded.lowercase(Locale.ROOT) == lowerTargetKey) return true
        }
        return false
    }

    private fun filterOutEncodedQueryKey(encodedQuery: String, lowerTargetKey: String): String {
        if (encodedQuery.isEmpty()) return ""
        val parts = encodedQuery.split('&')
        val kept = ArrayList<String>(parts.size)
        for (part in parts) {
            if (part.isEmpty()) continue
            val eqIdx = part.indexOf('=')
            val rawKey = if (eqIdx >= 0) part.substring(0, eqIdx) else part
            if (!isMatchingEncodedQueryKey(rawKey, lowerTargetKey)) {
                kept.add(part)
            }
        }
        return kept.joinToString("&")
    }

    /**
     * Computes the canonical segment/part deduplication key shared between playlist manifest proof
     * extraction and recorder staging/dedup tracking.
     *
     * Preserves canonical `scheme://host[:non-default-port]` (lowercased), strictly case-sensitive
     * path, and all non-ephemeral/structural query parameters while stripping only known ephemeral
     * auth/CDN signature and LL-HLS reload query parameters so distinct hosts or query-distinguished
     * resources never collide across renewals.
     */
    fun normalizeSegmentDedupKey(
        rawUrl: String,
        rangeOffset: Long? = null,
        rangeLength: Long? = null
    ): String {
        val trimmed = rawUrl.trim()
        val parsed = trimmed.toHttpUrlOrNull()
        val baseKey = if (parsed != null) {
            val scheme = parsed.scheme.lowercase(Locale.ROOT)
            val rawHost = parsed.host.lowercase(Locale.ROOT)
            val host = if (':' in rawHost && !rawHost.startsWith('[')) "[$rawHost]" else rawHost
            val defaultPort = when (scheme) {
                "https" -> 443
                "http" -> 80
                else -> -1
            }
            val authority = if (parsed.port > 0 && parsed.port != defaultPort) {
                "$host:${parsed.port}"
            } else {
                host
            }
            val keptQuery = filterNonEphemeralEncodedQuery(parsed.encodedQuery)
            if (keptQuery.isNotEmpty()) {
                "$scheme://$authority${parsed.encodedPath}?$keptQuery"
            } else {
                "$scheme://$authority${parsed.encodedPath}"
            }
        } else {
            val noFragment = trimmed.substringBefore('#')
            val queryIdx = noFragment.indexOf('?')
            val head = canonicalizeFallbackRfc3986(
                if (queryIdx >= 0) noFragment.substring(0, queryIdx) else noFragment
            )
            val rawQuery = if (queryIdx >= 0) noFragment.substring(queryIdx + 1) else null
            val keptQuery = filterNonEphemeralEncodedQuery(rawQuery)
            if (keptQuery.isNotEmpty()) "$head?$keptQuery" else head
        }
        return if (rangeOffset != null && rangeLength != null) {
            "$baseKey#$rangeOffset:$rangeLength"
        } else {
            baseKey
        }
    }

    /**
     * Returns `true` when [firstUrl] and [secondUrl] refer to the exact same canonical media
     * playlist resource (identical lowercased scheme/host/effective-port, exact case-sensitive
     * path, and identical non-auth structural query parameters), differing at most in ephemeral
     * auth/CDN signature query parameters or fragments.
     */
    fun isSamePlaylistResource(firstUrl: String, secondUrl: String): Boolean {
        val a = normalizeSegmentDedupKey(firstUrl)
        val b = normalizeSegmentDedupKey(secondUrl)
        return a.isNotEmpty() && a == b
    }

    private fun filterNonEphemeralEncodedQuery(encodedQuery: String?): String {
        if (encodedQuery.isNullOrEmpty()) return ""
        val parts = encodedQuery.split('&')
        val kept = ArrayList<String>(parts.size)
        for (part in parts) {
            if (part.isEmpty()) continue
            val eqIdx = part.indexOf('=')
            val key = if (eqIdx >= 0) part.substring(0, eqIdx) else part
            if (!isEphemeralQueryKey(key)) {
                kept.add(part)
            }
        }
        return kept.joinToString("&")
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
