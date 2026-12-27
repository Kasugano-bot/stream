package io.github.kasuganobot.stream.recorder

import io.github.kasuganobot.stream.core.platform.FlvTapBootstrap
import io.github.kasuganobot.stream.player.FlvConstants
import io.github.kasuganobot.stream.player.FlvKeyframeHistory
import io.github.kasuganobot.stream.player.FlvTag
import io.github.kasuganobot.stream.player.FlvTagSplicer
import io.github.kasuganobot.stream.player.FlvVideoCodec
import java.io.IOException
import java.io.OutputStream

internal class FlvCodecChangedException : IOException("直播视频编码发生变化，已保留切换前可播放的录像")

/**
 * Single-writer, keyframe-aligned FLV recording muxer capable of:
 * 1. **Mid-stream clean start (`ts = 0 ms`)** — seeding FLV header, `onMetaData`, AVC/HEVC/AV1
 *    sequence headers, and AAC sequence headers from [FlvTapBootstrap] so recording starts at the
 *    next keyframe with `0` extra HTTP connections.
 * 2. **Zero-copy tag emission** — rewriting 32-bit extended timestamps in a reusable 11-byte scratch
 *    array without mutating shared [FlvTag.raw] buffers owned by the player pipeline.
 * 3. **Seamless `sourceGeneration` transitions** — splicing across quality/line switches, 2s stall
 *    recoveries, and `Tap <-> Standalone` pause-bridge handovers with GOP overlap deduplication,
 *    in-band AVC `SPS/PPS` injection on config changes, and strictly monotonic per-track timestamps.
 */
internal class FlvRecordingMuxer(
    private val onHandoverGap: (Long) -> Unit = {}
) {

    private val scratch11 = ByteArray(11)
    val tracks = FlvRecordingTracks()

    private var hasSourceGeneration: Boolean = false
    private var activeSourceGeneration: Long = 0L
    private var lastMediaSegmentIndex = -1

    private var flvHeaderBytes: ByteArray? = null
    private var scriptTagRaw: ByteArray? = null
    private var videoSeqHeaderTagRaw: ByteArray? = null
    private var audioSeqHeaderTagRaw: ByteArray? = null
    private var hasVideoTrack: Boolean = false
    private var hasAudioTrack: Boolean = false
    private var seenVideoTagOrSeqHeader: Boolean = false

    var headerEmitted: Boolean = false
        private set

    var waitingKeyframe: Boolean = true
        private set

    private var epochOffsetMs: Long = 0L
    private var generationEpochCalibrated: Boolean = false
    private var skippedOverlapKeyframes: Int = 0

    private var prevGenerationLastRawVideoTs: Long = -1L
    private var prevGenerationLastRawAudioTs: Long = -1L
    private var currentRawVideoTs: Long = -1L
    private var currentRawAudioTs: Long = -1L

    private var lastOutVideoTs: Long = -1L
    private var lastOutAudioTs: Long = -1L

    private val keyframes = FlvKeyframeHistory()
    private val handoff = FlvHandoffHistory()
    private class PendingKey(
        val previous: FlvHandoffHistory.Anchor,
        val raw: ByteArray,
        val timestampMs: Long,
        val ptsMs: Long,
        val segment: Int,
        val out: OutputStream
    )
    private var pendingKey: PendingKey? = null
    private var lastKeyGeneration: Long? = null
    private var skipVideoThrough = -1L
    private var skipAudioThrough = -1L

    private var emittedVideoSeqPayload: ByteArray? = null
    private var emittedAudioSeqPayload: ByteArray? = null
    private var videoCodec: FlvVideoCodec? = null

    // A CDN can return bytes that disagree with the advertised line. Never append an
    // incompatible decoder configuration to the only playable copy of the recording.
    private fun checkVideoCodec(raw: ByteArray) {
        val next = FlvVideoCodec.read(raw) ?: return
        if (videoCodec != null && videoCodec != next) throw FlvCodecChangedException()
        videoCodec = next
    }

    private var gateAudioTagCount: Int = 0
    private var gateFirstAudioTs: Long = -1L

    val outputDurationMs: Long
        get() = maxOf(0L, lastOutVideoTs, lastOutAudioTs)

    var emittedMediaTagCount: Long = 0L
        private set

    var emittedMediaBytes: Long = 0L
        private set

    fun onBootstrap(bootstrap: FlvTapBootstrap) {
        checkSourceGeneration(bootstrap.sourceGeneration, bootstrapReceived = true)
        bootstrap.flvHeaderBytes?.takeIf { it.size >= 9 }?.let { flvHeaderBytes = it }
        bootstrap.scriptTagRaw?.takeIf { it.size >= MIN_FLV_TAG_BYTES }?.let { scriptTagRaw = it }
        bootstrap.videoSeqHeaderTagRaw?.takeIf { it.size >= MIN_FLV_TAG_BYTES }?.let {
            checkVideoCodec(it)
            videoSeqHeaderTagRaw = it
            seenVideoTagOrSeqHeader = true
            hasVideoTrack = true
        }
        bootstrap.audioSeqHeaderTagRaw?.takeIf { it.size >= MIN_FLV_TAG_BYTES }?.let {
            audioSeqHeaderTagRaw = it
            hasAudioTrack = true
        }
        if (bootstrap.hasVideoTrack) hasVideoTrack = true
        if (bootstrap.hasAudioTrack) hasAudioTrack = true
    }

    fun onFlvHeader(sourceGeneration: Long, headerBytes: ByteArray) {
        checkSourceGeneration(sourceGeneration)
        if (!headerEmitted && headerBytes.size >= 9) {
            flvHeaderBytes = headerBytes
        }
    }

    fun onOverflowDrop() {
        flushPendingKey()
        if (headerEmitted && expectsVideoTrack()) {
            waitingKeyframe = true
            resetAudioSafetyCounter()
        }
    }

    // No second matching packet arrived. Prefer retaining a possibly new picture.
    fun flushPendingKey() {
        val key = pendingKey ?: return
        pendingKey = null
        calibrateContinuationEpochIfNeeded(key.timestampMs, prevGenerationLastRawVideoTs)
        waitingKeyframe = false
        onFlvTag(activeSourceGeneration, key.raw, FlvConstants.TAG_VIDEO, key.timestampMs, key.ptsMs,
            isKeyframe = true, isSequenceHeader = false, out = key.out, segmentIndex = key.segment)
    }

    fun onFlvTag(
        sourceGeneration: Long,
        raw: ByteArray,
        type: Int,
        timestampMs: Long,
        ptsMs: Long,
        isKeyframe: Boolean,
        isSequenceHeader: Boolean,
        out: OutputStream,
        segmentIndex: Int = 0
    ) {
        if (raw.size < MIN_FLV_TAG_BYTES) return
        checkSourceGeneration(sourceGeneration)
        pendingKey?.let { key ->
            if (!isSequenceHeader && segmentIndex == key.segment &&
                handoff.confirms(key.previous, raw, timestampMs - key.timestampMs)
            ) {
                // Match in the output timeline. Each track can have a different
                // tail, and neither track should lose the first new packet.
                pendingKey = null
                epochOffsetMs = key.previous.time - key.timestampMs
                skipVideoThrough = lastOutVideoTs - epochOffsetMs
                skipAudioThrough = if (lastOutAudioTs < 0) -1L else lastOutAudioTs - epochOffsetMs
                prevGenerationLastRawVideoTs = skipVideoThrough
                prevGenerationLastRawAudioTs = skipAudioThrough
                waitingKeyframe = false
                keyframes.clear()
                tracks.clockRealignments++
            } else {
                flushPendingKey()
            }
        }

        when (type) {
            FlvConstants.TAG_SCRIPT -> {
                if (!headerEmitted) {
                    scriptTagRaw = raw
                }
                return
            }

            FlvConstants.TAG_VIDEO -> {
                checkVideoCodec(raw)
                hasVideoTrack = true
                seenVideoTagOrSeqHeader = true
                if (isSequenceHeader) {
                    videoSeqHeaderTagRaw = raw
                    if (headerEmitted) {
                        val prevPayload = emittedVideoSeqPayload
                        if (prevPayload != null && !payloadMatches(raw, prevPayload)) {
                            waitingKeyframe = true
                        }
                    }
                    return
                }
            }

            FlvConstants.TAG_AUDIO -> {
                hasAudioTrack = true
                if (isSequenceHeader) {
                    audioSeqHeaderTagRaw = raw
                    return
                }
            }

            else -> return
        }

        val videoKey = type == FlvConstants.TAG_VIDEO && isKeyframe
        val fingerprint = if (videoKey) keyframes.fingerprint(raw, videoSeqHeaderTagRaw) else 0L
        if (!headerEmitted) {
            if (!shouldUngateInitialStart(type, timestampMs, isKeyframe)) {
                return
            }
            emitInitialHeaderAndBootstrapTags(firstRawTs = timestampMs, firstTagType = type, out = out)
        } else if (waitingKeyframe) {
            if (!generationEpochCalibrated && videoKey &&
                timestampMs <= prevGenerationLastRawVideoTs &&
                (sourceGeneration == lastKeyGeneration || timestampMs > RESET_TO_ZERO_MAX_RAW_TS_MS) &&
                videoSeqHeaderTagRaw?.let { payloadMatches(it, emittedVideoSeqPayload) } != false
            ) {
                when (keyframes.match(timestampMs, fingerprint)) {
                    FlvKeyframeHistory.Match.EARLIER -> return // Keep waiting for the last recorded GOP.
                    FlvKeyframeHistory.Match.LATEST -> {
                        // The decoder reference is already in the file. The two tracks can have
                        // stopped at different times, so trim each one up to its own last tag.
                        skipVideoThrough = prevGenerationLastRawVideoTs
                        skipAudioThrough = prevGenerationLastRawAudioTs
                        // The first genuinely new packet might still be seconds past the
                        // old tail. Defer the gap check until that packet actually arrives.
                        waitingKeyframe = false
                        return
                    }
                    FlvKeyframeHistory.Match.NONE -> Unit
                }
            }
            if (!generationEpochCalibrated && videoKey && prevGenerationLastRawVideoTs >= 0 &&
                (timestampMs <= prevGenerationLastRawVideoTs ||
                    timestampMs - prevGenerationLastRawVideoTs > CONTINUOUS_AHEAD_WINDOW_MS) &&
                videoSeqHeaderTagRaw?.let { payloadMatches(it, emittedVideoSeqPayload) } != false &&
                audioSeqHeaderTagRaw?.let { payloadMatches(it, emittedAudioSeqPayload) } != false
            ) {
                handoff.candidate(raw, outputDurationMs)?.let { anchor ->
                    // Tags already own their buffers. Hold at most one bounded
                    // keyframe for one packet, never on the playback thread.
                    pendingKey = PendingKey(anchor, raw, timestampMs, ptsMs, segmentIndex, out)
                    return
                }
            }
            if (!tryUngateContinuation(type, timestampMs, isKeyframe)) return
        }

        val video = type == FlvConstants.TAG_VIDEO
        val skipThrough = if (video) skipVideoThrough else skipAudioThrough
        if (timestampMs <= skipThrough) return
        // The player already trimmed duplicate tags and kept the decoder reference across
        // in-place renewals. Recheck the clock once on the first retained media tag only.
        if (lastMediaSegmentIndex >= 0 && segmentIndex != lastMediaSegmentIndex) {
            generationEpochCalibrated = false
        }
        lastMediaSegmentIndex = segmentIndex
        if (!generationEpochCalibrated) {
            calibrateContinuationEpochIfNeeded(timestampMs, skipThrough, confirmedReplay = true)
        }
        if (video) {
            skipVideoThrough = -1L
            if (isKeyframe) {
                if (videoSeqHeaderTagRaw?.let { payloadMatches(it, emittedVideoSeqPayload) } == false) {
                    keyframes.clear()
                }
                keyframes.record(timestampMs, fingerprint)
                lastKeyGeneration = sourceGeneration
            }
        } else {
            skipAudioThrough = -1L
        }

        emitMediaTag(
            raw = raw,
            type = type,
            timestampMs = timestampMs,
            ptsMs = ptsMs,
            isKeyframe = isKeyframe,
            out = out
        )
    }

    private fun checkSourceGeneration(sourceGeneration: Long, bootstrapReceived: Boolean = false) {
        if (!hasSourceGeneration) {
            hasSourceGeneration = true
            activeSourceGeneration = sourceGeneration
            return
        }
        if (sourceGeneration == activeSourceGeneration) {
            if (!bootstrapReceived || !headerEmitted) return
        }
        flushPendingKey()
        handoff.endSource()
        // A quick stop/play can reopen the same stream before an independent pull starts.
        // Keep fingerprints across attachment IDs. Clock rebases and codec changes clear them.
        skipVideoThrough = -1L
        skipAudioThrough = -1L

        if (currentRawVideoTs >= 0L) {
            prevGenerationLastRawVideoTs = currentRawVideoTs
        }
        if (currentRawAudioTs >= 0L) {
            prevGenerationLastRawAudioTs = currentRawAudioTs
        }
        currentRawVideoTs = -1L
        currentRawAudioTs = -1L
        activeSourceGeneration = sourceGeneration
        lastMediaSegmentIndex = -1
        skippedOverlapKeyframes = 0
        generationEpochCalibrated = false
        resetAudioSafetyCounter()
        if (headerEmitted) {
            waitingKeyframe = true
        }
    }

    /** A paused pull with known video must hand back at a decodable picture. */
    val needsVideoAnchor: Boolean get() = expectsVideoTrack()

    /** Only the uninterrupted original request can reuse decoder references. */
    fun canContinueSource(generation: Long, segment: Int): Boolean =
        headerEmitted && !waitingKeyframe && generation == activeSourceGeneration &&
            lastMediaSegmentIndex >= 0 && segment == lastMediaSegmentIndex

    private fun expectsVideoTrack(): Boolean {
        if (seenVideoTagOrSeqHeader || videoSeqHeaderTagRaw != null || hasVideoTrack) return true
        val hdr = flvHeaderBytes
        if (hdr != null && hdr.size >= 5) {
            return (hdr[4].toInt() and FLV_FLAG_VIDEO) != 0
        }
        return !hasAudioTrack
    }

    private fun shouldUngateInitialStart(type: Int, timestampMs: Long, isKeyframe: Boolean): Boolean {
        if (type == FlvConstants.TAG_VIDEO) {
            return isKeyframe
        }
        // TAG_AUDIO
        if (!expectsVideoTrack()) {
            return true
        }
        if (seenVideoTagOrSeqHeader) {
            return false
        }
        return checkPureAudioSafetyValve(timestampMs)
    }

    private fun tryUngateContinuation(type: Int, timestampMs: Long, isKeyframe: Boolean): Boolean {
        if (type == FlvConstants.TAG_VIDEO) {
            if (!isKeyframe) return false
            val prevRaw = prevGenerationLastRawVideoTs
            if (!generationEpochCalibrated &&
                prevRaw > RESET_TO_ZERO_MAX_RAW_TS_MS && timestampMs > RESET_TO_ZERO_MAX_RAW_TS_MS &&
                videoSeqHeaderTagRaw?.let { payloadMatches(it, emittedVideoSeqPayload) } != false &&
                skippedOverlapKeyframes < 1 &&
                timestampMs in (prevRaw - OVERLAP_WINDOW_MS)..prevRaw
            ) {
                skippedOverlapKeyframes += 1
                return false
            }
            calibrateContinuationEpochIfNeeded(rawTs = timestampMs, prevRawTs = prevRaw)
            waitingKeyframe = false
            resetAudioSafetyCounter()
            return true
        }

        // TAG_AUDIO while waitingKeyframe
        if (seenVideoTagOrSeqHeader) {
            return false
        }
        if (expectsVideoTrack() && !checkPureAudioSafetyValve(timestampMs)) {
            return false
        }
        calibrateContinuationEpochIfNeeded(rawTs = timestampMs, prevRawTs = prevGenerationLastRawAudioTs)
        waitingKeyframe = false
        resetAudioSafetyCounter()
        return true
    }

    private fun calibrateContinuationEpochIfNeeded(
        rawTs: Long,
        prevRawTs: Long,
        confirmedReplay: Boolean = false
    ) {
        if (generationEpochCalibrated) return
        val maxLastOut = maxOf(lastOutVideoTs, lastOutAudioTs).coerceAtLeast(0L)
        val projectedTs = rawTs + epochOffsetMs
        val step = projectedTs - maxLastOut
        // Fresh audio can precede the previous video DTS by a few milliseconds. Keep their
        // relative timing after an exact replay match, even when the audio arrives first.
        val sameClock = confirmedReplay || (prevRawTs >= 0L && rawTs > prevRawTs &&
            rawTs - prevRawTs <= CONTINUOUS_AHEAD_WINDOW_MS)
        // An interruption can put the next key several seconds ahead. Preserve short timing
        // variations, but never write the entire disconnected interval as a frozen frame.
        if (!sameClock || (!confirmedReplay && step <= 0L) || step > MAX_HANDOVER_STEP_MS) {
            if (sameClock && step > MAX_HANDOVER_STEP_MS) onHandoverGap(step)
            epochOffsetMs = (maxLastOut + REBASE_STEP_MS) - rawTs
            keyframes.clear()
        }
        generationEpochCalibrated = true
    }

    private fun checkPureAudioSafetyValve(timestampMs: Long): Boolean {
        gateAudioTagCount += 1
        if (gateFirstAudioTs < 0L) {
            gateFirstAudioTs = timestampMs
        }
        val spanMs = (timestampMs - gateFirstAudioTs).coerceAtLeast(0L)
        return gateAudioTagCount >= PURE_AUDIO_SAFETY_TAG_COUNT && spanMs >= PURE_AUDIO_SAFETY_SPAN_MS
    }

    private fun resetAudioSafetyCounter() {
        gateAudioTagCount = 0
        gateFirstAudioTs = -1L
    }

    private fun emitInitialHeaderAndBootstrapTags(
        firstRawTs: Long,
        firstTagType: Int,
        out: OutputStream
    ) {
        val observedVideo = seenVideoTagOrSeqHeader || videoSeqHeaderTagRaw != null || firstTagType == FlvConstants.TAG_VIDEO
        val observedAudio = hasAudioTrack || audioSeqHeaderTagRaw != null || firstTagType == FlvConstants.TAG_AUDIO
        val observedFlags = (if (observedVideo) FLV_FLAG_VIDEO else 0) or
            (if (observedAudio) FLV_FLAG_AUDIO else 0)

        val srcHdr = flvHeaderBytes
        val headerOut = if (srcHdr != null &&
            srcHdr.size >= DEFAULT_FLV_HEADER.size &&
            srcHdr[0] == 'F'.code.toByte() &&
            srcHdr[1] == 'L'.code.toByte() &&
            srcHdr[2] == 'V'.code.toByte()
        ) {
            srcHdr.copyOf().also { copy ->
                val mergedFlags = (copy[4].toInt() and 0xFF) or observedFlags
                copy[4] = (if (mergedFlags != 0) mergedFlags else FLV_FLAGS_AV).toByte()
            }
        } else {
            DEFAULT_FLV_HEADER.copyOf().also { copy ->
                if (!observedVideo && observedAudio) {
                    copy[4] = FLV_FLAG_AUDIO.toByte()
                } else {
                    copy[4] = ((copy[4].toInt() and 0xFF) or observedFlags).toByte()
                }
            }
        }
        out.write(headerOut)
        tracks.header(headerOut)

        scriptTagRaw?.let { writeTagWithTimestamp(it, 0L, out) }
        videoSeqHeaderTagRaw?.let { seqRaw ->
            writeTagWithTimestamp(seqRaw, 0L, out)
            emittedVideoSeqPayload = extractTagPayload(seqRaw)
        }
        audioSeqHeaderTagRaw?.let { seqRaw ->
            writeTagWithTimestamp(seqRaw, 0L, out)
            tracks.tag(seqRaw, 0, seqRaw.size, FlvConstants.TAG_AUDIO, 0L, true)
            emittedAudioSeqPayload = extractTagPayload(seqRaw)
        }

        epochOffsetMs = -firstRawTs
        generationEpochCalibrated = true
        headerEmitted = true
        waitingKeyframe = false
        resetAudioSafetyCounter()
    }

    private fun emitMediaTag(
        raw: ByteArray,
        type: Int,
        timestampMs: Long,
        ptsMs: Long,
        isKeyframe: Boolean,
        out: OutputStream
    ) {
        var outTs = (timestampMs + epochOffsetMs).coerceAtLeast(0L)

        when (type) {
            FlvConstants.TAG_VIDEO -> {
                currentRawVideoTs = timestampMs
                if (lastOutVideoTs >= 0L && outTs <= lastOutVideoTs) {
                    outTs = lastOutVideoTs + 1L
                }
                var tagToWrite = raw
                val vidSeqRaw = videoSeqHeaderTagRaw
                if (vidSeqRaw != null) {
                    if (!payloadMatches(vidSeqRaw, emittedVideoSeqPayload)) {
                        handoff.clear()
                        val seqPayload = extractTagPayload(vidSeqRaw)
                        writeTagWithTimestamp(vidSeqRaw, outTs, out)
                        emittedVideoSeqPayload = seqPayload
                        if (isKeyframe) {
                            val inBandPrefix = FlvTagSplicer.parseAvcInBandSpsPps(seqPayload)
                            if (inBandPrefix != null) {
                                val ctsDelta = ptsMs - timestampMs
                                val wrapper = FlvTag(
                                    raw = raw,
                                    type = type,
                                    timestampMs = outTs,
                                    ptsMs = outTs + ctsDelta,
                                    isKeyframe = true,
                                    isSequenceHeader = false
                                )
                                if (FlvTagSplicer.isStandardAvcNaluPacket(wrapper)) {
                                    tagToWrite = FlvTagSplicer.prependAvcInBandNalUnits(wrapper, inBandPrefix).raw
                                }
                            }
                        }
                    }
                }
                writeTagWithTimestamp(tagToWrite, outTs, out)
                handoff.written(raw, outTs, isKeyframe)
                tracks.tag(tagToWrite, 0, tagToWrite.size, type, outTs, false)
                lastOutVideoTs = outTs
                emittedMediaTagCount += 1L
                emittedMediaBytes += tagToWrite.size.toLong()
            }

            FlvConstants.TAG_AUDIO -> {
                currentRawAudioTs = timestampMs
                if (lastOutAudioTs >= 0L && outTs <= lastOutAudioTs) {
                    outTs = lastOutAudioTs + 1L
                }
                val audSeqRaw = audioSeqHeaderTagRaw
                if (audSeqRaw != null) {
                    if (!payloadMatches(audSeqRaw, emittedAudioSeqPayload)) {
                        handoff.clear()
                        writeTagWithTimestamp(audSeqRaw, outTs, out)
                        tracks.tag(audSeqRaw, 0, audSeqRaw.size, type, outTs, true)
                        emittedAudioSeqPayload = extractTagPayload(audSeqRaw)
                    }
                }
                writeTagWithTimestamp(raw, outTs, out)
                handoff.written(raw, outTs, false)
                tracks.tag(raw, 0, raw.size, type, outTs, false)
                lastOutAudioTs = outTs
                emittedMediaTagCount += 1L
                emittedMediaBytes += raw.size.toLong()
            }
        }
    }

    /**
     * Writes [raw] to [out] with 32-bit extended FLV timestamp [timestampMs] using [scratch11]
     * so [raw] is NEVER mutated in place.
     */
    private fun writeTagWithTimestamp(raw: ByteArray, timestampMs: Long, out: OutputStream) {
        val ts = timestampMs.coerceIn(0L, 0xFFFFFFFFL)
        System.arraycopy(raw, 0, scratch11, 0, 11)
        scratch11[4] = ((ts ushr 16) and 0xFFL).toByte()
        scratch11[5] = ((ts ushr 8) and 0xFFL).toByte()
        scratch11[6] = (ts and 0xFFL).toByte()
        scratch11[7] = ((ts ushr 24) and 0xFFL).toByte()
        out.write(scratch11, 0, 11)
        out.write(raw, 11, raw.size - 11)
    }

    companion object {
        private const val MIN_FLV_TAG_BYTES = 15
        private const val FLV_FLAG_VIDEO = 0x01
        private const val FLV_FLAG_AUDIO = 0x04
        private const val FLV_FLAGS_AV = FLV_FLAG_VIDEO or FLV_FLAG_AUDIO

        private const val PURE_AUDIO_SAFETY_TAG_COUNT = 24
        private const val PURE_AUDIO_SAFETY_SPAN_MS = 600L

        private const val CONTINUOUS_AHEAD_WINDOW_MS = 12_000L
        private const val MAX_HANDOVER_STEP_MS = 500L
        private const val OVERLAP_WINDOW_MS = 10_000L
        private const val RESET_TO_ZERO_MAX_RAW_TS_MS = 2_500L
        private const val REBASE_STEP_MS = 33L

        private val DEFAULT_FLV_HEADER = byteArrayOf(
            'F'.code.toByte(),
            'L'.code.toByte(),
            'V'.code.toByte(),
            0x01,
            FLV_FLAGS_AV.toByte(),
            0x00,
            0x00,
            0x00,
            0x09,
            0x00,
            0x00,
            0x00,
            0x00
        )

        // The header normally stays unchanged for thousands of media tags. Compare in place.
        private fun payloadMatches(raw: ByteArray, previous: ByteArray?): Boolean {
            if (previous == null || raw.size - MIN_FLV_TAG_BYTES != previous.size) return false
            for (i in previous.indices) if (raw[11 + i] != previous[i]) return false
            return true
        }

        private fun extractTagPayload(raw: ByteArray): ByteArray {
            if (raw.size <= MIN_FLV_TAG_BYTES) return ByteArray(0)
            return raw.copyOfRange(11, raw.size - 4)
        }
    }
}
