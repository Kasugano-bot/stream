package io.github.kasuganobot.stream.player

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import io.github.kasuganobot.stream.core.model.DecodeMode
import java.util.Locale

/**
 * Custom [MediaCodecSelector] for Media3 [androidx.media3.exoplayer.DefaultRenderersFactory]
 * supporting dynamic Hardware-first with Software fallback ([DecodeMode.HARDWARE_DEFAULT])
 * and explicit Software-first decoding ([DecodeMode.SOFTWARE_ONLY]).
 */
@OptIn(UnstableApi::class)
class AdaptiveDecodeCodecSelector(
    @Volatile var mode: DecodeMode = DecodeMode.HARDWARE_DEFAULT,
    private val backingSelector: MediaCodecSelector = MediaCodecSelector.DEFAULT
) : MediaCodecSelector {

    // The selected preference may have fallen back. Match the actual initialization event
    // against the last video query (Media3 owns the cached entries).
    @Volatile private var lastVideoInfos: List<MediaCodecInfo> = emptyList()

    internal fun actualVideoHardware(name: String): Boolean? {
        val info = lastVideoInfos.firstOrNull { it.name == name }
        return when {
            info?.softwareOnly == true -> false
            info?.hardwareAccelerated == true -> true
            isSoftwareDecoderName(name) -> false
            else -> null
        }
    }

    @Throws(MediaCodecUtil.DecoderQueryException::class)
    override fun getDecoderInfos(
        mimeType: String,
        requiresSecureDecoder: Boolean,
        requiresTunnelingDecoder: Boolean
    ): List<MediaCodecInfo> {
        val decoders = backingSelector.getDecoderInfos(
            mimeType,
            requiresSecureDecoder,
            requiresTunnelingDecoder
        )
        if (mimeType.startsWith("video/")) lastVideoInfos = decoders
        if (decoders.size <= 1) return decoders

        return when (mode) {
            DecodeMode.HARDWARE_DEFAULT -> {
                val hardware = ArrayList<MediaCodecInfo>(decoders.size)
                val neutral = ArrayList<MediaCodecInfo>(2)
                val software = ArrayList<MediaCodecInfo>(decoders.size)
                for (info in decoders) {
                    when {
                        isHardwareAcceleratedCodec(info) -> hardware.add(info)
                        isSoftwareCodec(info) -> software.add(info)
                        else -> neutral.add(info)
                    }
                }
                software.sortBy { softwareRank(it.name) }
                buildList(decoders.size) {
                    addAll(hardware)
                    addAll(neutral)
                    addAll(software)
                }
            }

            DecodeMode.SOFTWARE_ONLY -> {
                val software = decoders
                    .filter { isSoftwareCodec(it) }
                    .sortedBy { softwareRank(it.name) }
                if (software.isNotEmpty()) {
                    software
                } else {
                    // Exotic MIME type with no registered software decoder: fall back to all decoders
                    decoders
                }
            }
        }
    }

    companion object {
        fun isSoftwareCodec(info: MediaCodecInfo): Boolean {
            if (info.softwareOnly) return true
            if (info.hardwareAccelerated) return false
            return isSoftwareDecoderName(info.name)
        }

        fun isHardwareAcceleratedCodec(info: MediaCodecInfo): Boolean {
            if (info.softwareOnly) return false
            if (info.hardwareAccelerated) return true
            return !isSoftwareDecoderName(info.name) && info.vendor
        }

        fun isSoftwareDecoderName(name: String): Boolean {
            val lower = name.trim().lowercase(Locale.ROOT)
            if (lower.isEmpty()) return false
            return lower.startsWith("c2.android.") ||
                lower.startsWith("omx.google.") ||
                lower.startsWith("c2.google.") ||
                lower.contains(".sw.") ||
                lower.endsWith(".sw") ||
                lower.contains("ffmpeg") ||
                lower.contains("dav1d") ||
                lower.contains("libvpx")
        }

        /**
         * Prefer modern Codec2 Android software decoders (e.g. c2.android.avc.decoder,
         * c2.android.hevc.decoder, c2.android.aac.decoder) ahead of legacy OMX wrappers.
         */
        private fun softwareRank(name: String): Int {
            val lower = name.lowercase(Locale.ROOT)
            return when {
                lower.startsWith("c2.android.") -> 0
                lower.startsWith("omx.google.") -> 1
                else -> 2
            }
        }
    }
}
