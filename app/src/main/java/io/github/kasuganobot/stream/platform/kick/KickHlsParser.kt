package io.github.kasuganobot.stream.platform.kick

import io.github.kasuganobot.stream.core.model.StreamQuality
import java.util.Locale
import kotlin.math.roundToInt
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * AWS IVS / RFC 8216 Multivariant (Master) `.m3u8` parser for Kick live streams.
 *
 * Key guarantees:
 * - Video quality ranking excludes `VIDEO="audio_only"`, pure audio tracks lacking video resolution & video codecs
 *   (`avc`/`hev`/`hvc`/`av01`/`vp09`), and `#EXT-X-MEDIA:TYPE=SUBTITLES` renditions.
 * - Uncapped dynamic sorting: `(pixelArea desc, frameRate desc, isSource [VIDEO=="chunked"] desc, codecPriority desc, bandwidth desc)`
 *   with zero hardcoded 1080p ceiling (natively supports `9.03 Mbps+ High@L5.1` 1080p60, 900p60, 1440p60 2K, 2160p60 4K, 120fps, etc.).
 * - Formats `VIDEO == "chunked"` (or rank #1 source tier) as `"原画 (${mediaName ?: spec})"` and remaining tiers as `720p60`, `480p`, `360p`, `160p`.
 */
internal object KickHlsParser {

    data class KickHlsVariant(
        val quality: StreamQuality,
        val url: String,
        val videoGroupId: String,
        val mediaName: String?,
        val baseLabel: String,
        val width: Int,
        val height: Int,
        val frameRate: Double,
        val isSource: Boolean,
        val codecs: String,
        val codecPriority: Int,
        val bandwidth: Long
    ) {
        val pixelArea: Long get() = width.toLong() * height.toLong()
    }

    private data class RawVariantCandidate(
        val url: String,
        val videoGroupId: String,
        val mediaName: String?,
        val width: Int,
        val height: Int,
        val frameRate: Double,
        val isSource: Boolean,
        val codecs: String,
        val codecPriority: Int,
        val bandwidth: Long
    ) {
        val pixelArea: Long get() = width.toLong() * height.toLong()
        val frameRateMilli: Int get() = (frameRate * 1000.0).roundToInt()
    }

    private val heightFpsLabelRegex = Regex("""(\d{3,4})p(\d{2,3})?""", RegexOption.IGNORE_CASE)

    private val videoCodecPrefixes = listOf("avc", "hev", "hvc", "av01", "vp09", "vp9", "dvh1", "dvhe")
    private val audioOnlyCodecPrefixes = listOf("mp4a", "opus", "ac-3", "ec-3", "flac", "alac")

    data class Renditions(val video: List<KickHlsVariant>, val audioUrl: String?)

    fun parseMasterPlaylist(playlistText: String, masterUrl: String): List<KickHlsVariant> =
        parseRenditions(playlistText, masterUrl).video

    fun parseRenditions(playlistText: String, masterUrl: String): Renditions {
        val lines = playlistText
            .lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toList()

        if (lines.isEmpty()) return Renditions(emptyList(), null)

        // Pass 1: Collect #EXT-X-MEDIA:TYPE=VIDEO group names and explicit audio-only / subtitle groups
        val videoMediaNames = LinkedHashMap<String, String>()
        val nonVideoGroupIds = HashSet<String>()
        val audioGroupIds = hashSetOf("audio_only")
        var explicitAudioUrl: String? = null
        var codecAudioUrl: String? = null

        for (line in lines) {
            if (!line.startsWith("#EXT-X-MEDIA:", ignoreCase = true)) continue
            val attrs = parseAttributeList(line.substringAfter(':'))
            val type = attrs["TYPE"].orEmpty().trim().uppercase(Locale.ROOT)
            val groupId = attrs["GROUP-ID"].orEmpty().trim()
            val name = attrs["NAME"].orEmpty().trim()

            when (type) {
                "SUBTITLES", "CLOSED-CAPTIONS" -> {
                    // Explicitly ignore subtitle / caption media renditions
                    if (groupId.isNotEmpty()) {
                        nonVideoGroupIds.add(groupId.lowercase(Locale.ROOT))
                    }
                }
                "AUDIO" -> {
                    if (groupId.equals("audio_only", ignoreCase = true) ||
                        name.equals("audio_only", ignoreCase = true) ||
                        name.equals("audio only", ignoreCase = true)
                    ) {
                        val normalized = groupId.lowercase(Locale.ROOT)
                        nonVideoGroupIds.add(normalized)
                        if (normalized.isNotBlank()) audioGroupIds.add(normalized)
                        attrs["URI"]?.let { uri ->
                            explicitAudioUrl = resolveUrl(masterUrl, uri).takeIf { it.isNotBlank() } ?: explicitAudioUrl
                        }
                    }
                }
                "VIDEO" -> {
                    if (groupId.equals("audio_only", ignoreCase = true) ||
                        name.equals("audio_only", ignoreCase = true) ||
                        name.equals("audio only", ignoreCase = true)
                    ) {
                        val normalized = groupId.lowercase(Locale.ROOT)
                        nonVideoGroupIds.add(normalized)
                        if (normalized.isNotBlank()) audioGroupIds.add(normalized)
                    } else if (groupId.isNotEmpty() && name.isNotEmpty()) {
                        videoMediaNames[groupId] = name
                    }
                }
            }
        }

        // Pass 2: Parse #EXT-X-STREAM-INF variant streams
        val rawCandidates = ArrayList<RawVariantCandidate>()
        var pendingStreamInfAttrs: Map<String, String>? = null

        for (line in lines) {
            when {
                line.startsWith("#EXT-X-STREAM-INF:", ignoreCase = true) -> {
                    pendingStreamInfAttrs = parseAttributeList(line.substringAfter(':'))
                }
                line.startsWith("#") -> {
                    // Keep pendingStreamInfAttrs across non-URI comments if any, except standalone media tags
                }
                else -> {
                    val attrs = pendingStreamInfAttrs
                    pendingStreamInfAttrs = null
                    if (attrs == null) continue

                    val videoGroup = attrs["VIDEO"].orEmpty().trim()
                    val videoGroupLower = videoGroup.lowercase(Locale.ROOT)

                    // Keep optional audio separate so it can never win a video rank or failover.
                    // Exclude captions and conflicting declarations, even when labelled audio_only.
                    val codecs = attrs["CODECS"].orEmpty().trim()
                    val isPureAudioCodec = codecs.isNotEmpty() && containsOnlyAudioCodec(codecs)
                    if (attrs["RESOLUTION"].isNullOrBlank() && (isPureAudioCodec || codecs.isBlank())) {
                        val explicit = videoGroupLower in audioGroupIds
                        if (explicit || (videoGroupLower.isBlank() && isPureAudioCodec)) {
                            val audio = resolveUrl(masterUrl, line)
                            if (audio.isNotBlank()) {
                                if (explicit) explicitAudioUrl = audio
                                else if (codecAudioUrl == null) codecAudioUrl = audio
                            }
                        }
                    }

                    // 1. Strictly filter VIDEO="audio_only" or any group marked non-video
                    if (videoGroupLower == "audio_only" ||
                        (videoGroupLower.isNotEmpty() && videoGroupLower in nonVideoGroupIds && !videoMediaNames.containsKey(videoGroup))
                    ) {
                        continue
                    }

                    val mediaName = if (videoGroup.isNotEmpty()) {
                        videoMediaNames[videoGroup]
                            ?: videoMediaNames.entries.firstOrNull { it.key.equals(videoGroup, ignoreCase = true) }?.value
                    } else {
                        null
                    }
                    if (mediaName != null &&
                        (mediaName.equals("audio_only", ignoreCase = true) || mediaName.equals("audio only", ignoreCase = true))
                    ) {
                        continue
                    }

                    val hasVideoCodec = containsVideoCodec(codecs)
                    if (isPureAudioCodec) {
                        continue
                    }

                    val parsedRes = parseResolution(attrs["RESOLUTION"])
                    val inferredRes = if (parsedRes == null) {
                        inferResolutionFromLabel(mediaName ?: videoGroup)
                    } else {
                        null
                    }
                    val width = parsedRes?.first ?: inferredRes?.first ?: 0
                    val height = parsedRes?.second ?: inferredRes?.second ?: 0

                    // 2. Strictly filter tracks with neither valid video resolution nor recognized video codec
                    if ((width <= 0 || height <= 0) && !hasVideoCodec) {
                        continue
                    }

                    val explicitFps = attrs["FRAME-RATE"]?.trim()?.toDoubleOrNull() ?: 0.0
                    val frameRate = if (explicitFps > 0.0) {
                        explicitFps
                    } else {
                        inferFrameRateFromLabel(mediaName ?: videoGroup)
                    }

                    val bandwidth = attrs["BANDWIDTH"]?.trim()?.toLongOrNull()
                        ?: attrs["AVERAGE-BANDWIDTH"]?.trim()?.toLongOrNull()
                        ?: 0L

                    val isSource = videoGroup.equals("chunked", ignoreCase = true) ||
                        videoGroup.equals("source", ignoreCase = true)

                    val resolvedUri = resolveUrl(masterUrl, line)
                    if (resolvedUri.isEmpty()) continue

                    rawCandidates.add(
                        RawVariantCandidate(
                            url = resolvedUri,
                            videoGroupId = videoGroup,
                            mediaName = mediaName,
                            width = width,
                            height = height,
                            frameRate = frameRate,
                            isSource = isSource,
                            codecs = codecs,
                            codecPriority = computeCodecPriority(codecs),
                            bandwidth = bandwidth
                        )
                    )
                }
            }
        }

        val audioUrl = explicitAudioUrl ?: codecAudioUrl

        // Uncapped dynamic high-quality sort:
        // (pixelArea desc, frameRate desc, isSource [VIDEO=="chunked"] desc, codecPriority desc, bandwidth desc)
        val sorted = rawCandidates.sortedWith(
            compareByDescending<RawVariantCandidate> { it.pixelArea }
                .thenByDescending { it.frameRateMilli }
                .thenByDescending { if (it.isSource) 1 else 0 }
                .thenByDescending { it.codecPriority }
                .thenByDescending { it.bandwidth }
        )

        val usedIds = HashSet<String>()
        val total = sorted.size
        val videos = sorted.mapIndexed { index, candidate ->
            val baseSpecLabel = buildBaseQualitySpecLabel(
                mediaName = candidate.mediaName,
                height = candidate.height,
                frameRate = candidate.frameRate,
                videoGroupId = candidate.videoGroupId,
                bandwidth = candidate.bandwidth
            )
            val displayName = if (candidate.isSource || index == 0) {
                if (baseSpecLabel.startsWith("原画")) {
                    baseSpecLabel
                } else {
                    "原画 ($baseSpecLabel)"
                }
            } else {
                baseSpecLabel
            }

            val rawId = candidate.videoGroupId.ifBlank { baseSpecLabel.lowercase(Locale.ROOT) }
            val uniqueId = if (usedIds.add(rawId)) {
                rawId
            } else {
                "${rawId}_${index}"
            }

            val bitrateKbps = (candidate.bandwidth / 1000L).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
            KickHlsVariant(
                quality = StreamQuality(
                    id = uniqueId,
                    name = displayName,
                    bitrate = bitrateKbps,
                    sortOrder = total - index
                ),
                url = candidate.url,
                videoGroupId = candidate.videoGroupId,
                mediaName = candidate.mediaName,
                baseLabel = baseSpecLabel,
                width = candidate.width,
                height = candidate.height,
                frameRate = candidate.frameRate,
                isSource = candidate.isSource,
                codecs = candidate.codecs,
                codecPriority = candidate.codecPriority,
                bandwidth = candidate.bandwidth
            )
        }
        return Renditions(videos, audioUrl)
    }

    private fun buildBaseQualitySpecLabel(
        mediaName: String?,
        height: Int,
        frameRate: Double,
        videoGroupId: String,
        bandwidth: Long
    ): String {
        val cleanMediaName = mediaName?.trim().orEmpty()
        val isGenericSourceAlias = cleanMediaName.equals("source", ignoreCase = true) ||
            cleanMediaName.equals("chunked", ignoreCase = true)

        if (cleanMediaName.isNotEmpty() && !isGenericSourceAlias) {
            return cleanMediaName
        }
        if (height > 0) {
            val roundedFps = frameRate.roundToInt()
            return if (roundedFps >= 48) {
                "${height}p${roundedFps}"
            } else {
                "${height}p"
            }
        }
        if (cleanMediaName.isNotEmpty()) {
            return cleanMediaName
        }
        if (videoGroupId.isNotBlank()) {
            return videoGroupId
        }
        return if (bandwidth > 0L) "${bandwidth / 1000L}kbps" else "Source"
    }

    internal fun containsVideoCodec(codecs: String): Boolean {
        if (codecs.isBlank()) return false
        return codecs.split(',').any { token ->
            val lower = token.trim().lowercase(Locale.ROOT)
            videoCodecPrefixes.any { prefix -> lower.startsWith(prefix) }
        }
    }

    private fun containsOnlyAudioCodec(codecs: String): Boolean {
        val tokens = codecs.split(',').map { it.trim().lowercase(Locale.ROOT) }.filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return false
        return tokens.all { tok -> audioOnlyCodecPrefixes.any { prefix -> tok.startsWith(prefix) } }
    }

    /**
     * Codec priority: AV1 (`av01`) > HEVC (`hev1`/`hvc1`/`dvh1`/`dvhe`) > VP9 (`vp09`/`vp9`) > AVC (`avc1`/`avc3`) > unknown.
     */
    internal fun computeCodecPriority(codecs: String): Int {
        if (codecs.isBlank()) return 0
        var best = 0
        for (rawToken in codecs.split(',')) {
            val tok = rawToken.trim().lowercase(Locale.ROOT)
            val score = when {
                tok.startsWith("av01") -> 400
                tok.startsWith("hev") || tok.startsWith("hvc") || tok.startsWith("dvh") -> 300
                tok.startsWith("vp09") || tok.startsWith("vp9") -> 200
                tok.startsWith("avc") -> {
                    // Differentiate High@L5.1 (`640033`) > High@L4.2 (`64002a`) > Main (`4d401f`) when resolution/fps tie
                    val profileHex = tok.substringAfter('.', "").take(6)
                    val profileBonus = when {
                        profileHex.startsWith("64", ignoreCase = true) -> 20
                        profileHex.startsWith("4d", ignoreCase = true) -> 10
                        else -> 0
                    }
                    100 + profileBonus
                }
                else -> 0
            }
            if (score > best) best = score
        }
        return best
    }

    private fun parseResolution(raw: String?): Pair<Int, Int>? {
        if (raw.isNullOrBlank()) return null
        val sepIdx = raw.indexOfAny(charArrayOf('x', 'X'))
        if (sepIdx <= 0 || sepIdx >= raw.lastIndex) return null
        val w = raw.substring(0, sepIdx).trim().toIntOrNull() ?: return null
        val h = raw.substring(sepIdx + 1).trim().toIntOrNull() ?: return null
        return if (w > 0 && h > 0) w to h else null
    }

    private fun inferResolutionFromLabel(label: String?): Pair<Int, Int>? {
        if (label.isNullOrBlank()) return null
        val match = heightFpsLabelRegex.find(label) ?: return null
        val h = match.groupValues[1].toIntOrNull() ?: return null
        if (h <= 0) return null
        val w = (h * 16 + 4) / 9
        return w to h
    }

    private fun inferFrameRateFromLabel(label: String?): Double {
        if (label.isNullOrBlank()) return 0.0
        val match = heightFpsLabelRegex.find(label) ?: return 0.0
        val fps = match.groupValues.getOrNull(2)?.toDoubleOrNull() ?: return 0.0
        return if (fps > 0.0) fps else 0.0
    }

    internal fun resolveUrl(baseUrl: String, targetUri: String): String {
        val trimmed = targetUri.trim()
        if (trimmed.isEmpty()) return ""
        if (trimmed.startsWith("https://", ignoreCase = true) || trimmed.startsWith("http://", ignoreCase = true)) {
            return KickJson.enforceHttpsIfRemote(trimmed)
        }
        if (trimmed.startsWith("//")) {
            val baseScheme = baseUrl.substringBefore("://", "https").lowercase(Locale.ROOT)
            return KickJson.enforceHttpsIfRemote("$baseScheme:$trimmed")
        }
        val parsedBase = baseUrl.toHttpUrlOrNull()
        if (parsedBase != null) {
            parsedBase.resolve(trimmed)?.toString()?.let { resolved ->
                return KickJson.enforceHttpsIfRemote(resolved)
            }
        }
        val baseWithoutQuery = baseUrl.substringBefore('?').substringBefore('#')
        val parentDir = baseWithoutQuery.substringBeforeLast('/', "")
        return if (parentDir.isNotEmpty()) {
            KickJson.enforceHttpsIfRemote("$parentDir/${trimmed.trimStart('/')}")
        } else {
            KickJson.enforceHttpsIfRemote(trimmed)
        }
    }

    /**
     * Quote-aware RFC 8216 attribute list parser supporting commas inside quoted strings
     * (e.g. `CODECS="avc1.64002A,mp4a.40.2"`).
     */
    internal fun parseAttributeList(raw: String): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        var i = 0
        val n = raw.length
        while (i < n) {
            while (i < n && (raw[i] == ',' || raw[i].isWhitespace())) i++
            if (i >= n) break

            val eqIdx = raw.indexOf('=', i)
            if (eqIdx <= i) break
            val key = raw.substring(i, eqIdx).trim().uppercase(Locale.ROOT)
            i = eqIdx + 1

            val value: String
            if (i < n && raw[i] == '"') {
                i++ // skip opening quote
                val sb = StringBuilder()
                while (i < n) {
                    val ch = raw[i]
                    if (ch == '\\' && i + 1 < n) {
                        sb.append(raw[i + 1])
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
                while (i < n && raw[i] != ',') i++
            } else {
                val commaIdx = raw.indexOf(',', i)
                if (commaIdx < 0) {
                    value = raw.substring(i).trim()
                    i = n
                } else {
                    value = raw.substring(i, commaIdx).trim()
                    i = commaIdx + 1
                }
            }
            if (key.isNotEmpty()) {
                result[key] = value
            }
        }
        return result
    }
}
