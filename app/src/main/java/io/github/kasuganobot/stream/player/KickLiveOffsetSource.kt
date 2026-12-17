package io.github.kasuganobot.stream.player

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.hls.HlsManifest
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import androidx.media3.exoplayer.source.ForwardingTimeline
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.WrappingMediaSource

/**
 * Use the first ordinary Kick media playlist Media3 already loaded. The master playlist
 * doesn't contain the reload interval. Publishing the adjusted default position and speed
 * control target together avoids a second download, a visible seek or an immediate catch-up.
 */
@OptIn(UnstableApi::class)
internal class KickLiveOffsetSource(
    source: MediaSource,
    private val requestedMs: Long,
    private val onTarget: (reloadMs: Long, targetMs: Long) -> Unit
) : WrappingMediaSource(source) {
    private var selectedMs: Long? = null

    override fun onChildSourceInfoRefreshed(newTimeline: Timeline) {
        val window = if (newTimeline.windowCount == 1) newTimeline.getWindow(0, Timeline.Window()) else null
        val playlist = (window?.manifest as? HlsManifest)?.mediaPlaylist
        val live = window?.liveConfiguration
        if (window == null || !window.isDynamic || live == null || playlist == null ||
            playlist.hasEndTag || playlist.playlistType == HlsMediaPlaylist.PLAYLIST_TYPE_VOD ||
            playlist.segments.isEmpty() || playlist.startOffsetUs != C.TIME_UNSET ||
            playlist.serverControl.canBlockReload || playlist.partTargetDurationUs != C.TIME_UNSET ||
            playlist.trailingParts.isNotEmpty() || playlist.durationUs <= 0L
        ) {
            refreshSourceInfo(newTimeline)
            return
        }
        val ageMs = if (playlist.hasProgramDateTime) {
            (System.currentTimeMillis() - playlist.endTimeUs / 1_000L)
                .takeIf { it in 0L..StreamPlayerController.HLS_LIVE_MAX_OFFSET_MS } ?: 0L
        } else 0L
        val reloadMs = playlist.targetDurationUs / 1_000L
        // Don't chase variations in the playlist age on every refresh.
        val targetMs = selectedMs ?: initialOffset(requestedMs, reloadMs, ageMs, playlist.durationUs).also {
            selectedMs = it
            onTarget(reloadMs, it)
        }
        val boundedMs = targetMs.coerceAtMost(playlist.durationUs / 1_000L + ageMs)
        if (boundedMs <= requestedMs || boundedMs <= live.targetOffsetMs) {
            refreshSourceInfo(newTimeline)
            return
        }
        val positionUs = (playlist.durationUs - (boundedMs - ageMs) * 1_000L).coerceAtLeast(0L)
        val startUs = playlist.segments.lastOrNull { it.relativeStartTimeUs <= positionUs }?.relativeStartTimeUs ?: 0L
        val config = live.buildUpon().setTargetOffsetMs(boundedMs).build()
        refreshSourceInfo(object : ForwardingTimeline(newTimeline) {
            override fun getWindow(windowIndex: Int, window: Window, defaultPositionProjectionUs: Long): Window {
                super.getWindow(windowIndex, window, defaultPositionProjectionUs)
                window.liveConfiguration = config
                window.defaultPositionUs = if (defaultPositionProjectionUs > window.durationUs - startUs) {
                    C.TIME_UNSET
                } else startUs + defaultPositionProjectionUs
                return window
            }
        })
    }

    companion object {
        internal fun initialOffset(requestedMs: Long, reloadMs: Long, ageMs: Long, durationUs: Long): Long {
            val age = ageMs.takeIf { it in 0L..StreamPlayerController.HLS_LIVE_MAX_OFFSET_MS } ?: 0L
            return startupTargetMs(requestedMs, reloadMs, age).coerceAtMost(durationUs / 1_000L + age)
        }

        internal fun startupTargetMs(requestedMs: Long, reloadMs: Long, ageMs: Long): Long {
            if (reloadMs <= requestedMs - StreamPlayerController.HLS_PLAYLIST_GRACE_MS) return requestedMs
            return StreamPlayerController.hlsRecoveryOffsetMs(requestedMs, reloadMs, ageMs)
        }
    }
}
