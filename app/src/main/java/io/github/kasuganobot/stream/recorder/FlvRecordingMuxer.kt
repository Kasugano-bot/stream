package io.github.kasuganobot.stream.recorder

import io.github.kasuganobot.stream.core.platform.FlvTapBootstrap
import io.github.kasuganobot.stream.player.FlvConstants
import io.github.kasuganobot.stream.player.FlvTag
import io.github.kasuganobot.stream.player.FlvTagSplicer
import java.io.OutputStream
import java.util.zip.CRC32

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
internal class FlvRecordingMuxer {

    private val scratch11 = ByteArray(11)

    private var hasSourceGeneration: Boolean = false
    private var activeSourceGeneration: Long = 0L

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

    // Re-enabling a video track can reopen the same Media3 source at the last GOP. Keep a
    // fingerprint, never a full keyframe, and compare only at a confirmed same-source reset.
    private val keyCrc = CRC32()
    private var lastKeyTs = -1L
    private var lastKeyCrc = -1L
    private var skipVideoThrough = -1L
    private var skipAudioThrough = -1L

    private var emittedVideoSeqPayload: ByteArray? = null
    private var emittedAudioSeqPayload: ByteArray? = null

    private var gateAudioTagCount: Int = 0
    private var gateFirstAudioTs: Long = -1L

    var emittedMediaTagCount: Long = 0L
        private set

    var emittedMediaBytes: Long = 0L
        private set

    fun onBootstrap(bootstrap: FlvTapBootstrap) {
        checkSourceGeneration(bootstrap.sourceGeneration, bootstrapReceived = true)
        bootstrap.flvHeaderBytes?.takeIf { it.size >= 9 }?.let { flvHeaderBytes = it }
        bootstrap.scriptTagRaw?.takeIf { it.size >= MIN_FLV_TAG_BYTES }?.let { scriptTagRaw = it }
        bootstrap.videoSeqHeaderTagRaw?.takeIf { it.size >= MIN_FLV_TAG_BYTES }?.let {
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
        if (headerEmitted && expectsVideoTrack()) {
            waitingKeyframe = true
            resetAudioSafetyCounter()
        }
    }

    fun onFlvTag(
        sourceGeneration: Long,
        raw: ByteArray,
        type: Int,
        timestampMs: Long,
        ptsMs: Long,
        isKeyframe: Boolean,
        isSequenceHeader: Boolean,
        out: OutputStream
    ) {
        if (raw.size < MIN_FLV_TAG_BYTES) return
        checkSourceGeneration(sourceGeneration)

        when (type) {
            FlvConstants.TAG_SCRIPT -> {
                if (!headerEmitted) {
                    scriptTagRaw = raw
                }
                return
            }

            FlvConstants.TAG_VIDEO -> {
                hasVideoTrack = true
                seenVideoTagOrSeqHeader = true
                if (isSequenceHeader) {
                    videoSeqHeaderTagRaw = raw
                    if (headerEmitted) {
                        val newPayload = extractTagPayload(raw)
                        val prevPayload = emittedVideoSeqPayload
                        if (prevPayload != null && !newPayload.contentEquals(prevPayload)) {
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

        if (!headerEmitted) {
            if (!shouldUngateInitialStart(type, timestampMs, isKeyframe)) {
                return
            }
            emitInitialHeaderAndBootstrapTags(firstRawTs = timestampMs, firstTagType = type, out = out)
        } else if (waitingKeyframe) {
            if (!generationEpochCalibrated && type == FlvConstants.TAG_VIDEO && isKeyframe &&
                timestampMs == lastKeyTs && timestampMs >= prevGenerationLastRawVideoTs - OVERLAP_WINDOW_MS &&
                keyFingerprint(raw) == lastKeyCrc &&
                videoSeqHeaderTagRaw?.let { extractTagPayload(it).contentEquals(emittedVideoSeqPayload) } != false
            ) {
                // The decoder reference frame is already in the file. Retain the original epoch
                // and the unseen tail of that GOP, even when audio and video stop at different DTS.
                skipVideoThrough = prevGenerationLastRawVideoTs
                skipAudioThrough = prevGenerationLastRawAudioTs
                generationEpochCalibrated = true
                waitingKeyframe = false
                return
            }
            if (!tryUngateContinuation(type, timestampMs, isKeyframe)) return
        }

        if (type == FlvConstants.TAG_VIDEO) {
            if (timestampMs <= skipVideoThrough) return
            skipVideoThrough = -1L
            if (isKeyframe) {
                lastKeyTs = timestampMs
                lastKeyCrc = keyFingerprint(raw)
            }
        } else {
            if (timestampMs <= skipAudioThrough) return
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

    private fun keyFingerprint(raw: ByteArray): Long {
        keyCrc.reset()
        keyCrc.update(raw)
        return keyCrc.value
    }

    private fun checkSourceGeneration(sourceGeneration: Long, bootstrapReceived: Boolean = false) {
        if (!hasSourceGeneration) {
            hasSourceGeneration = true
            activeSourceGeneration = sourceGeneration
            return
        }
        if (sourceGeneration == activeSourceGeneration) {
            if (!bootstrapReceived || !headerEmitted) return
        } else {
            lastKeyTs = -1L
        }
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
        skippedOverlapKeyframes = 0
        generationEpochCalibrated = false
        resetAudioSafetyCounter()
        if (headerEmitted) {
            waitingKeyframe = true
        }
    }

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
                prevRaw > RESET_TO_ZERO_MAX_RAW_TS_MS &&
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

    private fun calibrateContinuationEpochIfNeeded(rawTs: Long, prevRawTs: Long) {
        if (generationEpochCalibrated) return
        val maxLastOut = maxOf(lastOutVideoTs, lastOutAudioTs).coerceAtLeast(0L)
        val projectedTs = rawTs + epochOffsetMs
        val keepSameEpoch = prevRawTs >= 0L &&
            rawTs > prevRawTs &&
            (rawTs - prevRawTs) <= CONTINUOUS_AHEAD_WINDOW_MS &&
            projectedTs > maxLastOut
        if (!keepSameEpoch) {
            epochOffsetMs = (maxLastOut + REBASE_STEP_MS) - rawTs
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

        scriptTagRaw?.let { writeTagWithTimestamp(it, 0L, out) }
        videoSeqHeaderTagRaw?.let { seqRaw ->
            writeTagWithTimestamp(seqRaw, 0L, out)
            emittedVideoSeqPayload = extractTagPayload(seqRaw)
        }
        audioSeqHeaderTagRaw?.let { seqRaw ->
            writeTagWithTimestamp(seqRaw, 0L, out)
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
                    val seqPayload = extractTagPayload(vidSeqRaw)
                    val prevPayload = emittedVideoSeqPayload
                    if (prevPayload == null || !seqPayload.contentEquals(prevPayload)) {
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
                    val seqPayload = extractTagPayload(audSeqRaw)
                    val prevPayload = emittedAudioSeqPayload
                    if (prevPayload == null || !seqPayload.contentEquals(prevPayload)) {
                        writeTagWithTimestamp(audSeqRaw, outTs, out)
                        emittedAudioSeqPayload = seqPayload
                    }
                }
                writeTagWithTimestamp(raw, outTs, out)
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

        private fun extractTagPayload(raw: ByteArray): ByteArray {
            if (raw.size <= MIN_FLV_TAG_BYTES) return ByteArray(0)
            return raw.copyOfRange(11, raw.size - 4)
        }
    }
}
