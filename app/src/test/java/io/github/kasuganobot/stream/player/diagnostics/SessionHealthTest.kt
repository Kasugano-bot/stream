package io.github.kasuganobot.stream.player.diagnostics

import androidx.media3.common.Player
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionHealthTest {
    private val active = WatchState(phase = Phase.PLAYING, mode = WatchMode.HW, interactive = true, audio = true, video = true)

    @Test
    fun onlySameWorkloadCanCarryOverAShortBuffer() {
        val buffering = active.copy(phase = Phase.BUFFERING)
        assertTrue(active.keepsPowerWindow(buffering))
        assertTrue(buffering.keepsPowerWindow(active))
        assertTrue(!active.keepsPowerWindow(active.copy(phase = Phase.PAUSED)))
        assertTrue(!buffering.keepsPowerWindow(active.copy(phase = Phase.PREPARING)))
        assertTrue(!active.keepsPowerWindow(active.copy(phase = Phase.SUPPRESSED)))
        assertTrue(!active.keepsPowerWindow(buffering.copy(mode = WatchMode.SW)))
        assertTrue(!active.keepsPowerWindow(active.copy(visibility = Visibility.PIP)))
        assertTrue(!active.keepsPowerWindow(active.copy(video = false)))
        assertTrue(!active.keepsPowerWindow(active.copy(interactive = false)))
    }

    @Test
    fun hourMilestonesRequireActualPlaybackNotTimeInTheRoom() {
        val h = SessionHealth(1000)
        h.update(2000, active.copy(phase = Phase.PREPARING))
        h.update(6000, active)
        h.frame(6100)
        h.frame(7500)
        for (minute in 1..65) h.update(6000L + minute * 60_000, active)
        assertEquals(3_900_000L, h.playedMs)
        assertEquals(3_900_000L, h.longestMs)
        val line = h.summary()
        assertTrue(line, line.contains("playHours=1 uninterruptedHours=1"))
        assertTrue(line.contains("firstPlayMs=5000 firstFrameMs=5100"))
        assertTrue(line.contains("hwMs=3900000"))
        assertTrue(line.contains("rebuffer=0 rebufferMs=0"))
    }

    @Test
    fun recoveryWaitCoversTheWholeSourceReplacementAndKeepsPureBufferTime() {
        val h = SessionHealth(0)
        h.update(10, active.copy(phase = Phase.PREPARING))
        h.update(170, active.copy(phase = Phase.RECOVERING))
        h.update(3100, active)
        h.update(16_800, active.copy(phase = Phase.BUFFERING))
        h.update(17_382, active)
        h.update(25_435, active.copy(phase = Phase.BUFFERING))
        h.update(35_818, active.copy(phase = Phase.PREPARING))
        h.update(40_000, active.copy(phase = Phase.RECOVERING))
        h.update(41_000, active.copy(phase = Phase.STOPPED))
        h.update(55_000, active.copy(phase = Phase.PREPARING, interactive = false))
        h.update(78_500, active.copy(phase = Phase.PREPARING))
        h.update(87_964, active)
        val line = h.summary()
        assertTrue("rebuffer=2 rebufferMs=10965 maxRebufferMs=10383" in line)
        val expected = "recoveryWaitMs=63111 maxRecoveryWaitMs=62529 offRecoveryWaitMs=23500"
        assertTrue(line, expected in line)
        assertTrue(expected in h.checkpoint())
    }

    @Test
    fun pauseFocusAndManualQualityChangeDoNotExtendRecovery() {
        val h = SessionHealth(0)
        h.update(100, active)
        h.update(500, active.copy(phase = Phase.PREPARING))
        h.update(4000, active)
        h.update(5000, active.copy(phase = Phase.RECOVERING))
        h.update(5600, active.copy(phase = Phase.PAUSED))
        h.update(9000, active.copy(phase = Phase.PREPARING))
        h.update(15000, active)
        h.update(16000, active.copy(phase = Phase.BUFFERING))
        h.update(17200, active.copy(phase = Phase.SUPPRESSED))
        h.update(32000, active)
        assertTrue("recoveryWaitMs=1800 maxRecoveryWaitMs=1200 offRecoveryWaitMs=0" in h.summary())
    }

    @Test
    fun unobservedPeriodSplitsRecoveryAndUnfinishedWaitIsReported() {
        val h = SessionHealth(0)
        h.update(100, active)
        h.update(500, active.copy(phase = Phase.BUFFERING))
        h.update(1900, active.copy(phase = Phase.PREPARING))
        assertEquals(120000L, h.update(121900, active.copy(phase = Phase.PREPARING)))
        h.update(123900, active.copy(phase = Phase.PREPARING))
        assertTrue("recoveryWaitMs=3400 maxRecoveryWaitMs=2000" in h.summary())
        assertTrue("gaps=1 unobservedMs=120000" in h.summary())
    }

    @Test
    fun focusPauseRetryAndManualPreparationAreNotRebuffers() {
        val h = SessionHealth(0)
        h.update(1000, active)
        h.update(6000, active.copy(phase = Phase.BUFFERING))
        h.update(7000, active.copy(phase = Phase.BUFFERING))
        h.refresh()
        h.update(8500, active.copy(phase = Phase.PREPARING))
        h.update(9500, active)
        h.update(10500, active.copy(phase = Phase.SUPPRESSED))
        h.update(13000, active.copy(phase = Phase.PAUSED))
        h.update(18000, active.copy(phase = Phase.PREPARING))
        h.update(19000, active.copy(mode = WatchMode.SW))
        h.update(20000, active)
        val line = h.summary()
        assertTrue(line, line.contains("playMs=7000 longestPlayMs=5000"))
        assertTrue(line.contains("hwMs=6000 swMs=1000"))
        assertTrue(line.contains("rebuffer=1 rebufferMs=2500 maxRebufferMs=2500"))
        assertTrue(line.contains("pauseMs=5000 suppressedMs=2500"))
        assertTrue(line.contains("refresh=1 resumedAfterRefresh=1"))
    }

    @Test
    fun recordsPlayerErrorsEvenWhenTheDecoderWasReleasedAndCountsOnlyObservedResumes() {
        val session = SessionHealth(1000)
        session.update(1100, active)
        session.playerError(2000, 4003)
        session.update(2000, active.copy(phase = Phase.RECOVERING, mode = WatchMode.VIDEO_UNKNOWN))
        assertTrue("lastErrorCode=4003 lastErrorAtMs=1000 resumedAfterError=0 lastErrorResumeMs=-" in session.summary())
        session.update(2100, active.copy(phase = Phase.PREPARING))
        session.update(2835, active.copy(mode = WatchMode.SW))
        session.update(3000, active.copy(mode = WatchMode.SW))
        assertTrue("resumedAfterError=1 lastErrorResumeMs=835" in session.summary())
        session.playerError(5000, 2001)
        session.update(5000, active.copy(phase = Phase.STOPPED))
        assertTrue("errors=2 " in session.summary() && "lastErrorResumeMs=-" in session.summary())
    }

    @Test
    fun resolveErrorWithoutRecoveringPhaseRecordsErrorCodeWithoutInflatingRecoveryWait() {
        val session = SessionHealth(1000)
        // Initial open fails to resolve stream -> stays STOPPED, never enters Phase.RECOVERING
        session.playerError(2000, -1001)
        session.update(2000, active.copy(phase = Phase.STOPPED, audio = false, video = false))
        session.update(7000, active.copy(phase = Phase.STOPPED, audio = false, video = false))
        val stoppedSummary = session.summary()
        assertTrue(stoppedSummary, "errors=1 " in stoppedSummary)
        assertTrue(stoppedSummary, "lastErrorCode=-1001 lastErrorAtMs=1000" in stoppedSummary)
        assertTrue(stoppedSummary, "recoveryWaitMs=0 maxRecoveryWaitMs=0 offRecoveryWaitMs=0" in stoppedSummary)

        // Later succeeds and starts playing -> observes resume, recoveryWaitMs stays 0
        session.update(8000, active)
        val resumedSummary = session.summary()
        assertTrue(resumedSummary, "resumedAfterError=1 lastErrorResumeMs=6000" in resumedSummary)
        assertTrue(resumedSummary, "recoveryWaitMs=0 maxRecoveryWaitMs=0 offRecoveryWaitMs=0" in resumedSummary)

        // Mid-playback line/quality resolve fails while still PLAYING -> stays PLAYING, no interruption or recovery wait
        session.playerError(12000, -1001)
        session.update(12000, active)
        session.update(17000, active)
        val playingSummary = session.summary()
        assertTrue(playingSummary, "errors=2 " in playingSummary)
        assertTrue(playingSummary, "lastErrorCode=-1001 lastErrorAtMs=11000" in playingSummary)
        assertTrue(playingSummary, "interruptions=0" in playingSummary)
        assertTrue(playingSummary, "recoveryWaitMs=0 maxRecoveryWaitMs=0 offRecoveryWaitMs=0" in playingSummary)
    }

    @Test
    fun incompleteObservationBreaksTheStreakAndDoesNotManufactureAnHour() {
        val h = SessionHealth(0)
        h.update(0, active)
        for (minute in 1..35) h.update(minute * 60_000L, active)
        assertEquals(600_000L, h.update(45 * 60_000L, active))
        for (minute in 46..75) h.update(minute * 60_000L, active)
        val line = h.summary()
        assertTrue(line, line.contains("playHours=1 uninterruptedHours=0"))
        assertTrue(line.contains("unobservedMs=600000"))
        assertEquals(35 * 60_000L, h.longestMs)
    }

    @Test
    fun intentionalLongPauseIsNotASystemFreezeOrAudioLoss() {
        val h = SessionHealth(0)
        val off = active.copy(interactive = false, saver = true, restricted = true, keyguard = true)
        h.update(0, active)
        h.update(1000, off)
        h.update(6000, off.copy(phase = Phase.BUFFERING))
        h.update(8000, off.copy(phase = Phase.SUPPRESSED, idle = true))
        h.update(9000, off.copy(phase = Phase.PAUSED))
        h.update(309000, active)
        val line = h.summary()
        assertTrue(line, "gaps=0 unobservedMs=0" in line)
        assertTrue("offSaverMs=308000 offIdleMs=1000 offRestrictedMs=308000" in line)
        assertTrue("offPauseMs=300000 offBufferMs=2000 offSuppressedMs=1000" in line)
        assertTrue("lockedPlayMs=5000 offMs=308000 offPlayMs=5000" in line)
    }

    @Test
    fun separatesDisabledBackgroundPlaybackFromLowPowerStandbyAndSkipsUnseenTime() {
        val session = SessionHealth(0L)
        val off = active.copy(interactive = false, lowPowerStandby = true, backgroundAllowed = true)
        session.update(0, active)
        session.update(1500, off)
        session.update(6500, off.copy(phase = Phase.PAUSED, backgroundAllowed = false))
        session.update(8500, off.copy(lowPowerStandby = false))
        session.update(12000, off)
        session.update(200000, active)
        val line = session.summary()
        assertTrue(line, "offStandbyEnabledMs=7000 offBgDisabledMs=2000" in line)
        assertTrue(line, "offPauseMs=2000" in line && "offMs=10500 offPlayMs=8500" in line)
        assertTrue(line, "gaps=1 unobservedMs=188000" in line)
    }

    @Test
    fun lockAudioPulsesDistinguishProgressFlatAndDecoderChange() {
        val h = SessionHealth(0)
        val off = active.copy(
            interactive = false, keyguard = true, service = true, backgroundAllowed = true,
            visibility = Visibility.BACKGROUND, mode = WatchMode.VIDEO_DISABLED, video = false
        )
        h.update(0, active)
        h.update(2000, off)
        h.audioPulse(2000, 100)
        h.update(62000, off)
        h.audioPulse(62000, 1000)
        h.update(122000, off.copy(service = false))
        h.audioPulse(122000, 1000)
        h.resetAudio()
        h.audioPulse(182000, 42)
        h.update(182000, off.copy(phase = Phase.BUFFERING))
        h.update(184000, active)
        val line = h.summary()
        assertTrue(line, line.contains("offMs=182000 offPlayMs=180000 offListenMs=180000"))
        assertTrue(line.contains("offNoFgsPlayMs=60000 offInterrupt=1"))
        assertTrue(line.contains("offAudioAdvanced=1 offAudioFlat=1 offAudioUnknown=1"))
    }

    @Test
    fun pausedPlayerNeverMapsToSuppressedAndIdleBackgroundTelemetryStaysQuiet() {
        // Paused by user (playWhenReady = false, not interrupted) MUST remain PAUSED even if OS reports suppression
        assertEquals(
            Phase.PAUSED,
            PlaybackMonitor.resolvePlaybackPhase(
                playWhenReady = false,
                isPlaying = false,
                playbackState = Player.STATE_READY,
                playbackSuppressionReason = Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS,
                isAudioFocusInterrupted = false,
                preparing = false
            )
        )
        // Active playback suppressed by transient phone call / alarm maps to SUPPRESSED
        assertEquals(
            Phase.SUPPRESSED,
            PlaybackMonitor.resolvePlaybackPhase(
                playWhenReady = true,
                isPlaying = false,
                playbackState = Player.STATE_READY,
                playbackSuppressionReason = Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS,
                isAudioFocusInterrupted = true,
                preparing = false
            )
        )

        // Overnight paused + background + no FGS + not recording silences screen/trim telemetry wakeups
        assertTrue(
            PlaybackMonitor.shouldSuppressIdleBackgroundTelemetry(
                phase = Phase.PAUSED,
                visibility = Visibility.BACKGROUND,
                foregroundServiceActive = false,
                isRecording = false
            )
        )
        // Active playback, foreground, PiP, active FGS, or active recording must keep full telemetry
        assertFalse(
            PlaybackMonitor.shouldSuppressIdleBackgroundTelemetry(
                phase = Phase.PLAYING,
                visibility = Visibility.BACKGROUND,
                foregroundServiceActive = false,
                isRecording = false
            )
        )
        assertFalse(
            PlaybackMonitor.shouldSuppressIdleBackgroundTelemetry(
                phase = Phase.PAUSED,
                visibility = Visibility.APP,
                foregroundServiceActive = false,
                isRecording = false
            )
        )
        assertFalse(
            PlaybackMonitor.shouldSuppressIdleBackgroundTelemetry(
                phase = Phase.PAUSED,
                visibility = Visibility.BACKGROUND,
                foregroundServiceActive = true,
                isRecording = false
            )
        )
        assertFalse(
            PlaybackMonitor.shouldSuppressIdleBackgroundTelemetry(
                phase = Phase.PAUSED,
                visibility = Visibility.BACKGROUND,
                foregroundServiceActive = false,
                isRecording = true
            )
        )
    }

    @Test
    fun resolveErrorPhasePreservesActivePhasesAndOnlyMapsOpenToStopped() {
        assertEquals(Phase.STOPPED, PlaybackMonitor.resolveErrorPhase(Phase.OPEN))
        for (phase in listOf(
            Phase.PREPARING,
            Phase.PLAYING,
            Phase.PAUSED,
            Phase.SUPPRESSED,
            Phase.BUFFERING,
            Phase.RECOVERING,
            Phase.STOPPED
        )) {
            assertEquals(phase, PlaybackMonitor.resolveErrorPhase(phase))
        }
    }
}
