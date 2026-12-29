package io.github.kasuganobot.stream.core.log

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import androidx.annotation.RequiresApi
import io.github.kasuganobot.stream.core.model.Platform

/**
 * Derive a short index from the two already-scrubbed segments **only** during export. There is
 * no second history, so rotation and Clear apply to both the timeline and its summary.
 */
internal class PlaybackDigest {
    /** Derive the last substantial wait from existing transitions, including pre-upgrade logs.
     * Excludes startup. Do not turn a pause, a missing interval or an exit into a recovery. */
    private class WaitEvidence {
        private var hasPlayed = false
        private var started = -1L
        private var lastAt = -1L
        var latest: String? = null
            private set

        fun gap() {
            started = -1L
            hasPlayed = false
        }

        fun observe(phase: String, atMs: Long) {
            if (atMs < 0 || atMs < lastAt) return
            lastAt = atMs
            when (phase) {
                "BUFFERING", "RECOVERING" -> if (hasPlayed && started < 0) started = atMs
                "PREPARING", "STOPPED" -> Unit // A refresh can span several player states.
                "PLAYING", "PAUSED", "SUPPRESSED", "END" -> {
                    if (started >= 0 && atMs - started >= 2_000L) {
                        val result = when (phase) {
                            "PLAYING" -> "resumed"
                            "PAUSED" -> "paused"
                            "SUPPRESSED" -> "suppressed"
                            else -> "ended"
                        }
                        latest = "startAtMs=$started waitMs=${atMs - started} result=$result"
                    }
                    if (phase == "PLAYING") hasPlayed = true
                    started = -1L
                }
            }
        }
    }

    private class Session(val platform: String, val version: String) {
        val wait = WaitEvidence()
        var summary = ""
        var net = ""
        var sample = ""
        var power = ""
        var offSample = ""
        var videoSample = ""
        var trend: PlaybackTrend? = null
        var exit = ""
        var audio = ""
        val ended get() = token(summary, "why") == "end"
        val unfinished get() = !ended && exit.isNotEmpty()
        val newerSample get() = !ended && (field(sample, "atMs") ?: -1L) > (field(summary, "wallMs") ?: -1L)

        // A minute sample may have advanced by up to five minutes beyond the most recent report.
        // Never replace an explicit end, or add overlapping snapshots together.
        fun metric(key: String): Long? {
            val reported = field(summary, key)
            if (ended) return reported
            val sampled = if (newerSample) field(sample, key) else null
            val incident = if (key == "audioSinkErrors" || key == "underruns") field(audio, key) else null
            if (sampled == null && incident == null) return reported
            return maxOf(reported ?: 0L, sampled ?: 0L, incident ?: 0L)
        }

        fun played() = metric("playMs") ?: 0L
        fun worstWait() = maxOf(metric("maxRecoveryWaitMs") ?: 0L, metric("maxRebufferMs") ?: 0L)
    }

    private val sessions = LinkedHashMap<String, Session>()
    private var mixed = ""

    fun collect(safe: String) {
        for (line in safe.lineSequence()) {
            if (line.length !in 50..4096) continue
            if (line.startsWith("I/WatchEvent ", 24) || line.startsWith("W/WatchEvent ", 24)) {
                // Event payloads can contain arbitrary text. Only accept a known state and
                // a monotonic counter, never copy event text into the public summary.
                val header = EVENT.find(line) ?: continue
                val session = sessions[header.groupValues[1]] ?: continue
                if (session.platform != header.groupValues[2] || session.version != header.groupValues[3]) continue
                if (session.ended) continue
                val data = line.substring(header.value.length)
                if (data.startsWith("gapMs=")) session.wait.gap()
                if (data.startsWith("event=")) {
                    val phase = token(data, "state")?.takeIf { it in phaseLabels } ?: continue
                    session.wait.observe(phase, field(data, "atMs") ?: continue)
                }
                continue
            }
            if (!line.startsWith("I/Watch", 24)) continue
            val header = LINE.find(line) ?: continue
            val type = header.groupValues[1]
            val body = line.substring(header.value.length).trimEnd()
            val prefix = PREFIX.find(body) ?: continue
            val id = prefix.groupValues[1]
            val platform = prefix.groupValues[2]
            val version = prefix.groupValues[3]
            val payload = body.substring(prefix.value.length)
            if (Platform.entries.none { it.id == platform } || !safeMetrics(payload)) continue
            if (type == "Mixed") {
                mixed = line.take(19) + " " + payload
                continue
            }
            val session = sessions.getOrPut(id) { Session(platform, version) }
            if (session.platform != platform || session.version != version) continue
            when (type) {
                "Session" -> {
                    session.summary = line.take(19) + " " + body
                    if (session.ended) field(payload, "wallMs")?.let { session.wait.observe("END", it) }
                }
                "Net" -> session.net = payload
                "Sample" -> {
                    session.sample = payload
                    if (payload.startsWith("why=minute ")) {
                        val trend = session.trend ?: PlaybackTrend().also { session.trend = it }
                        trend.observe(payload)
                    }
                    if (" screen=0 " in payload) session.offSample = payload
                    if (" state=PLAYING " in payload && (" mode=HW " in payload || " mode=SW " in payload)) {
                        session.videoSample = payload
                    }
                }
                "Power" -> session.power = payload
                "Exit" -> if (token(payload, "previousSession") == "unfinished") session.exit = payload
                "Audio" -> session.audio = payload
            }
        }
    }

    private fun totals(items: List<Session>): String = buildString {
        append("runs=${items.size} playedRuns=${items.count { it.played() > 0L }}")
        append(" unfinished=${items.count { it.unfinished }}")
        for (key in totalKeys) {
            var sum = 0L
            var measured = false
            for (session in items) {
                val value = session.metric(key)?.takeIf { it >= 0L } ?: continue
                if (value > Long.MAX_VALUE - sum) {
                    measured = false
                    break
                }
                sum += value
                measured = true
            }
            if (measured) append(" $key=$sum")
        }
    }

    fun render(): String {
        val recent = sessions.values.filter { it.summary.isNotEmpty() }.asReversed()
        if (recent.isEmpty()) return ""
        // Keep the most relevant sessions even after browsing many short-lived rooms.
        val selected = linkedSetOf<Session>()
        recent.firstOrNull { it.unfinished }?.let { selected.add(it) }
        val latestWait = recent.firstOrNull { it.wait.latest != null }
        latestWait?.let { selected.add(it) }
        recent.maxByOrNull { it.worstWait() }?.takeIf { it.worstWait() >= 1_000L }?.let { selected.add(it) }
        recent.maxByOrNull { it.metric("maxRestoreFrameMs") ?: 0L }
            ?.takeIf { (it.metric("maxRestoreFrameMs") ?: 0L) > 0L }?.let { selected.add(it) }
        recent.maxByOrNull { it.played() }?.let { selected.add(it) }
        recent.firstOrNull { (it.metric("audioSinkErrors") ?: 0L) > 0L || (it.metric("underruns") ?: 0L) > 0L }
            ?.let { selected.add(it) }
        recent.firstOrNull { (field(it.summary, "errors") ?: 0L) > 0L }?.let { selected.add(it) }
        recent.maxByOrNull { field(it.summary, "offMs") ?: 0L }
            ?.takeIf { it.offSample.isNotEmpty() }?.let { selected.add(it) }
        recent.firstOrNull { field(it.summary, "hwVsSwDeviceSavingPct") != null }?.let { selected.add(it) }
        recent.firstOrNull { field(it.summary, "hwLessRiseDc") != null }?.let { selected.add(it) }
        recent.firstOrNull { it.power.isNotEmpty() }?.let { selected.add(it) }
        for (platform in listOf("twitch", "kick")) {
            recent.firstOrNull { it.platform == platform && it.played() > 0 }?.let { selected.add(it) }
            recent.firstOrNull { it.platform == platform && it.net.isNotEmpty() }?.let { selected.add(it) }
        }
        selected.addAll(recent.take(4))
        return buildString {
            appendLine("--- PureStream 播放实测摘要（日志共 ${recent.size} 次，优先收录退出、卡顿、长播和海外线路）---")
            appendLine("按进房去重，未结束时采用较新的累计样本。unfinished 只统计重启后补记的未结束会话，不能据此认定崩溃。")
            appendLine("WatchTotals ${totals(recent)}")
            latestWait?.let {
                appendLine("最近一次有结束记录的播放等待（≥2 秒，resumed 表示恢复播放）")
                appendLine("WatchRecentWait platform=${it.platform} v=${it.version} run=${token(it.summary, "run")} ${it.wait.latest}")
            }
            val versions = recent.groupBy { it.version }
            for ((version, runs) in versions.entries.take(MAX_VERSIONS)) {
                appendLine("WatchVersion v=$version ${totals(runs)}")
            }
            if (versions.size > MAX_VERSIONS) appendLine("仅列最近 ${MAX_VERSIONS} 个版本，合计包含全部版本。")
            appendLine("电池温度以 0.1°C 计，功耗为整机估算。软硬解比较限同场景，缺测记为 -，观测空档不计入播放。")
            appendLine("耗时为 次数/均值/P95 上界/最大值（ms），分片按完整下载计。")
            if (mixed.isNotEmpty()) {
                appendLine("最近一次跨场次整机估算含切台与短时浏览，不参与解码节电对比。")
                appendLine("WatchMixed $mixed")
            }
            var included = 0
            for (item in selected) {
                if (included == 10) break
                val block = buildString {
                    appendLine("WatchSession ${item.summary}")
                    if (item.newerSample) {
                        append("  WatchProgress atMs=${field(item.sample, "atMs")}")
                        for (key in progressKeys) field(item.sample, key)?.let { append(" $key=$it") }
                        appendLine()
                    }
                    if (item.unfinished) appendLine("  WatchExit ${item.exit}")
                    if (item.audio.isNotEmpty()) appendLine("  WatchAudio ${item.audio}")
                    if (item.net.isNotEmpty()) appendLine("  WatchNet ${item.net}")
                    if (item.power.isNotEmpty()) appendLine("  WatchPower ${item.power}")
                    item.trend?.let { append(it.render(item.played())) }
                    val samples = linkedSetOf(item.videoSample, item.offSample, item.sample)
                    for (sample in samples) if (sample.isNotEmpty()) appendLine("  WatchSample $sample")
                }
                if (length + block.length > MAX_CHARS) continue
                append(block)
                included++
            }
        }
    }

    companion object {
        private const val MAX_CHARS = 28_000
        private const val MAX_VERSIONS = 8
        private val totalKeys = listOf(
            "playMs", "rebuffer", "rebufferMs", "recoveryWaitMs", "refresh", "resumedAfterRefresh", "keptSource",
            "errors", "audioSinkErrors", "underruns", "videoRestores", "restoreFrames", "restorePlaying", "restoreBufferMs"
        )
        private val progressKeys = listOf("playMs", "longestPlayMs", "rebuffer", "rebufferMs", "recoveryWaitMs")
        private val LINE = Regex(
            """^\d{4}-\d\d-\d\d \d\d:\d\d:\d\d\.\d{3} I/Watch(Session|Net|Sample|Power|Mixed|Exit|Audio) \[[^\]\r\n]{1,80}]: """
        )
        // Keep the legacy phone grammar. Only admit the release script's X.Y.Z-tv.N
        // suffix, with bounded decimal fields, since the version is copied into public text.
        private const val TV_VERSION = """[0-9]{1,9}\.[0-9]{1,9}\.[0-9]{1,9}-tv\.[1-9][0-9]{0,8}"""
        private const val RUN_HEADER = """run=(\d{13}) platform=([a-z]{1,12}) v=([0-9.]{1,20}|$TV_VERSION) """
        private val PREFIX = Regex("^$RUN_HEADER")
        private val EVENT = Regex(
            """^\d{4}-\d\d-\d\d \d\d:\d\d:\d\d\.\d{3} [IW]/WatchEvent \[[^\]\r\n]{1,80}]: $RUN_HEADER"""
        )
        // Do not carry arbitrary strings, URLs or user fields from old/multiline logs to the clipboard.
        private val numericKeys = """
            pid wallMs playMs longestPlayMs playHours uninterruptedHours firstPlayMs firstFrameMs
            hwMs swMs unknownVideoMs audioOnlyMs videoDisabledMs pauseMs suppressedMs rebuffer rebufferMs
            maxRebufferMs interruptions refresh keptSource resumedAfterRefresh errors unexpectedEnd underruns audioSinkErrors
            recoveryWaitMs maxRecoveryWaitMs offRecoveryWaitMs
            lastErrorCode lastErrorAtMs resumedAfterError lastErrorResumeMs
            videoCodecErrors bgPlayMs lockedPlayMs offMs offPlayMs offListenMs offNoFgsPlayMs offInterrupt
            offSaverMs offIdleMs offRestrictedMs offPauseMs offBufferMs offSuppressedMs offAudioAdvanced
            offStandbyEnabledMs offBgDisabledMs lowPowerStandby standbyExempt standbyBucket
            offAudioFlat offAudioUnknown gaps unobservedMs longestGapMs videoOut dropped audioOut screen lock
            bgAllowed fgs audio video mute samples sampleAgeMs heapPeakMiB nativePeakMiB netChanges save idle
            bgRestricted exempt fgsFailures fgsTimeouts taskRemoved pctStart pctLast plugSeen battStartDc battLastDc
            peakDc thermalMax windows hwTempMs hwRiseDcPer5Min hwMeasuredMs hwDeviceMw
            hwWindowMs swWindowMs hwRiseDc swRiseDc hwFps swFps hwKbps swKbps
            swMeasuredMs swDeviceMw hwVsSwDeviceSavingPct hwLessRiseDc hwMw swMw atMs chat rec pct battDc
            thermal plug discharging uAh nWh mV hz movingChat viewIdle cpuPermille heapMiB nativeMiB rateMs renderFps mediaKbps netBytesPerSec
            bufferMs windowMs windowRebufferMs displayVaries fpsAvg kbpsAvg battEndDc riseDc deviceMw deviceMa usedUah runs reasonCode
            atEpochMs importance status pssKb rssKb observedMs afterObservedMs afterBackgroundMs lastFgs trim
            leaveHintAtMs mediaAtMs stopAtMs sinkAtMs sinkCode sinkRecoverable sinkDeltaMs sinkAfterMs
            underrunAtMs underrunBytes underrunBufferMs underrunFeedMs underrunAfterMs
            videoRestores restoreFrames restorePlaying restoreFrameMs restoreReadyMs maxRestoreFrameMs restoreBufferMs
            hlsSegmentTargetMs hlsTargetMs hlsOffsetMs hlsEdgeSeeks hlsEdgeRetries
            listMs segMs segKiB loadKbps slowSeg listErr segErr loadCancel ok httpErr
            lastHttpErr cancel timeout dnsErr connectErr tlsErr ioErr dialFail noDial dnsMs dialMs tlsMs headersMs
        """.trim().split(Regex("""\s+""")).toSet()
        private val numeric = Regex("""(?:-|-?\d{1,19}(?:/\d{1,19}){0,3})(?:->(?:-|\d{1,3}))?""")
        private val label = Regex("""[a-zA-Z_]{1,40}""")
        private val net = Regex("""(?:vpn\+)?(?:wifi|cell|ethernet|other|offline|unknown)(?:\+unvalidated)?(?:\+metered)?""")
        private val format = Regex("""pending|(?:FLV|HLS)(?:-[a-zA-Z0-9?]{1,16}-[\d?]{1,6}x[\d?]{1,6}@(?:(?:fmt|label)\d{1,3}|\?))?""")
        private val codec = Regex("""[a-zA-Z0-9._-]{1,72}""")
        private val brightness = Regex("""-|(?:auto|sys|win)\d{1,6}""")

        private fun safeMetrics(payload: String): Boolean = payload.split(' ').all { token ->
            val pair = token.removePrefix("api{").removePrefix("cdn{").removeSuffix("}")
            val key = pair.substringBefore('=')
            val value = pair.substringAfter('=', "")
            when (key) {
                "why", "endReason", "source" -> label.matches(value)
                "view" -> value in visibilityLabels
                "mode" -> value in modeLabels
                "state" -> value in phaseLabels
                "osExit" -> value in osExitLabels
                "previousSession" -> value == "unfinished"
                "refreshPolicy" -> value == "HIGH_120HZ" || value == "ADAPTIVE_VIDEO_60HZ" || value == "SAVER_60HZ"
                "exitHint" -> value in exitHints
                "lastEvent" -> value in lifecycleLabels
                "serviceEvent" -> value in serviceLabels
                "host" -> value in hostLabels
                "activityEvent" -> value in activityLabels
                "mediaAction" -> value in mediaLabels
                "stopCause" -> value in stopCauses
                "issue" -> value == "sink" || value == "underrun"
                "sinkKind" -> value in sinkKinds
                "sinkAfter", "underrunAfter" -> value in audioChecks
                "net" -> net.matches(value)
                "fmt", "pairFmt" -> format.matches(value)
                "decoder", "lastVideoBeforeError" -> codec.matches(value)
                "brightness" -> brightness.matches(value)
                else -> key in numericKeys && numeric.matches(value)
            }
        }

        private fun token(text: String, key: String): String? {
            val offset = if (text.startsWith("$key=")) 0 else {
                val marker = text.indexOf(" $key=")
                if (marker < 0) return null
                marker + 1
            }
            val start = offset + key.length + 1
            val end = text.indexOf(' ', start)
            return text.substring(start, if (end < 0) text.length else end)
        }
        private fun field(text: String, key: String) = token(text, key)?.toLongOrNull()

        private val watchTags = setOf("WatchSession", "WatchEvent", "WatchSample", "WatchAudio")
        private val visibilityLabels = setOf("APP", "BACKGROUND", "PIP")
        private val modeLabels = setOf("HW", "SW", "AUDIO_ONLY", "VIDEO_DISABLED", "VIDEO_UNKNOWN")
        private val phaseLabels = setOf("OPEN", "PREPARING", "PLAYING", "PAUSED", "SUPPRESSED", "BUFFERING", "RECOVERING", "STOPPED")
        private val osExitLabels = setOf("unknown", "other", "crash", "nativeCrash", "anr", "lowMemory",
            "userRequested", "userStopped", "excessiveResources", "signal", "permissionChange",
            "dependencyDied", "freezer", "packageStateChange", "packageUpdated", "self")
        private val backgroundHosts = setOf("BACKGROUND", "retained")
        private val hostLabels = setOf("active", "APP", "BACKGROUND", "PIP", "recreating", "retained",
            "destroyed", "finishing", "pipDestroyed", "none")
        private val serviceLabels = setOf("serviceStarted", "serviceStopRequested", "serviceDestroyed", "taskRemoved",
            "serviceTimeout", "serviceRejected", "serviceFailed", "mediaStop", "none")
        private val activityLabels = setOf("activityStop", "activityRecreating", "activityFinishing", "activityPipStop",
            "activityResume", "userLeaveHint", "pipDismissed", "none")
        private val mediaLabels = setOf("notificationPlay", "notificationPause", "notificationStop", "sessionPlay",
            "sessionPause", "sessionStop", "pipPlay", "pipStop", "none")
        private val stopCauses = setOf("disabled", "roomClosed", "playerReleased", "playbackFailed", "ended",
            "paused", "released", "startRejected", "startFailed", "promotionRejected", "timeout",
            "mediaStop", "taskRemoved", "noController", "none")
        private val lifecycleLabels = hostLabels + serviceLabels + activityLabels + mediaLabels +
            setOf("hostDestroyed", "SCREEN_ON", "SCREEN_OFF", "USER_PRESENT", "trimMemory")
        private val sinkKinds = setOf("discontinuity", "write", "init", "config", "timestamp", "other")
        private val audioChecks = setOf("pending", "advanced", "flat", "unknown")

        private val exitHints = setOf(
            "none", "unclassified", "taskRemoval", "forceStop", "powerPolicy", "freeze",
            "memory", "cached", "backgroundLimit", "update"
        )

        /** Android only promises human-readable text. Never store the original string. */
        internal fun classifyDescription(description: String?): String {
            val text = description?.take(512)?.lowercase()?.replace('_', ' ')?.replace('-', ' ')
            if (text.isNullOrBlank()) return "none"
            return when {
                "remove task" in text || "task removed" in text || "remove from recents" in text -> "taskRemoval"
                "force stop" in text || "stop app" in text -> "forceStop"
                "battery saver" in text || "power save" in text || "powerkeeper" in text ||
                    "power policy" in text || "省电" in text -> "powerPolicy"
                "freez" in text || "frozen" in text || "冻结" in text -> "freeze"
                "low memory" in text || "memory pressure" in text || "lmkd" in text -> "memory"
                "cached" in text || "empty process" in text -> "cached"
                "background restrict" in text || "background limit" in text -> "backgroundLimit"
                "package update" in text || "system update" in text -> "update"
                else -> "unclassified"
            }
        }

        data class Pending(
            val prefix: String, val pid: Int, val observedMs: Long?, val lastEvent: String, val lastFgs: Long?,
            val evidence: String, val backgroundAtMs: Long?
        )

        /** Only the last app process and last room can have been interrupted by process death. */
        fun unfinished(tail: List<LogEntry>): Pending? {
            val latest = tail.lastOrNull { it.tag == "WatchSession" || it.tag == "AppInit" } ?: return null
            if (latest.tag != "WatchSession" || token(latest.message, "why") == "end") return null
            val prefix = PREFIX.find(latest.message)?.value ?: return null
            val pid = field(latest.message, "pid")?.takeIf { it in 1..Int.MAX_VALUE } ?: return null
            val lines = tail.asReversed().takeWhile { it.tag != "AppInit" }
                .filter { it.tag in watchTags && it.message.startsWith(prefix) }
            val observed = lines.maxOfOrNull {
                (field(it.message, "atMs") ?: field(it.message, "wallMs")) ?: -1L
            }?.takeIf { it >= 0L }
            fun label(key: String, accepted: Set<String>, eventFallback: Boolean = false): String =
                lines.firstNotNullOfOrNull {
                    token(it.message, key)?.takeIf(accepted::contains)
                        ?: if (eventFallback) token(it.message, "event")?.takeIf(accepted::contains) else null
                } ?: "none"
            fun timestamp(key: String): Long? = lines.firstNotNullOfOrNull {
                token(it.message, key)
            }?.toLongOrNull()?.takeIf { it >= 0 && observed != null && it <= observed }

            val event = label("event", lifecycleLabels)
            val fgs = lines.firstNotNullOfOrNull { field(it.message, "fgs")?.takeIf { flag -> flag in 0L..1L } }
            val host = label("host", hostLabels, eventFallback = true)
            val background = lines.firstOrNull { token(it.message, "event") in visibilityLabels }
                ?.takeIf { token(it.message, "event") == "BACKGROUND" && host in backgroundHosts }
                ?.let { field(it.message, "atMs") }?.takeIf { it >= 0L }
            // Keep evidence from independent categories. Later memory or service callbacks should not
            // erase a user action. Never copy arbitrary lifecycle values from an old log segment.
            val evidence = "host=$host serviceEvent=${label("serviceEvent", serviceLabels, eventFallback = true)}" +
                " activityEvent=${label("activityEvent", activityLabels)} leaveHintAtMs=${timestamp("leaveHintAtMs") ?: "-"}" +
                " mediaAction=${label("mediaAction", mediaLabels)} mediaAtMs=${timestamp("mediaAtMs") ?: "-"}" +
                " stopCause=${label("stopCause", stopCauses)} stopAtMs=${timestamp("stopAtMs") ?: "-"}"
            return Pending(prefix, pid.toInt(), observed, event, fgs, evidence, background)
        }

        /** Only query our own process. A text hint is evidence, not an attribution to an OEM. */
        fun exitSummary(context: Context, pending: Pending): String {
            val prefix = pending.prefix
            val started = prefix.substringAfter('=').substringBefore(' ').toLong()
            val result = if (Build.VERSION.SDK_INT >= 30) {
                runCatching { findExit(context, pending, started) }.getOrNull()
            } else null
            return "${prefix}previousSession=unfinished osExit=${result ?: "unknown"}" +
                " lastEvent=${pending.lastEvent} lastFgs=${pending.lastFgs ?: "-"} observedMs=${pending.observedMs ?: "-"} ${pending.evidence}"
        }

        @RequiresApi(30)
        private fun findExit(context: Context, pending: Pending, started: Long): String? {
            val pid = pending.pid
            val am = context.getSystemService(ActivityManager::class.java) ?: return null
            val exit = am.getHistoricalProcessExitReasons(context.packageName, pid, 4)
                .firstOrNull {
                    it.pid == pid && it.processName == context.packageName &&
                        it.timestamp in started..System.currentTimeMillis()
                } ?: return null
            val kind = when (exit.reason) {
                ApplicationExitInfo.REASON_CRASH -> "crash"
                ApplicationExitInfo.REASON_CRASH_NATIVE -> "nativeCrash"
                ApplicationExitInfo.REASON_ANR -> "anr"
                ApplicationExitInfo.REASON_LOW_MEMORY -> "lowMemory"
                ApplicationExitInfo.REASON_USER_REQUESTED -> "userRequested"
                ApplicationExitInfo.REASON_USER_STOPPED -> "userStopped"
                ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "excessiveResources"
                ApplicationExitInfo.REASON_SIGNALED -> "signal"
                ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "permissionChange"
                ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "dependencyDied"
                ApplicationExitInfo.REASON_FREEZER -> "freezer"
                ApplicationExitInfo.REASON_PACKAGE_STATE_CHANGE -> "packageStateChange"
                ApplicationExitInfo.REASON_PACKAGE_UPDATED -> "packageUpdated"
                ApplicationExitInfo.REASON_EXIT_SELF -> "self"
                else -> "other"
            }
            val since = pending.observedMs?.let { exit.timestamp - started - it }?.takeIf { it >= 0L }
            val afterBackground = pending.backgroundAtMs?.let { exit.timestamp - started - it }?.takeIf { it >= 0L }
            return "$kind reasonCode=${exit.reason} atEpochMs=${exit.timestamp} importance=${exit.importance}" +
                " status=${exit.status} pssKb=${exit.pss.takeIf { it > 0L } ?: "-"} rssKb=${exit.rss.takeIf { it > 0L } ?: "-"}" +
                " exitHint=${classifyDescription(exit.description)} afterObservedMs=${since ?: "-"}" +
                " afterBackgroundMs=${afterBackground ?: "-"}"
        }
    }
}
