package io.github.kasuganobot.stream.core.log

import android.content.Context
import android.net.Uri
import android.os.Build
import android.system.Os
import android.system.OsConstants
import android.util.Log
import io.github.kasuganobot.stream.core.openDocumentOutput
import io.github.kasuganobot.stream.BuildConfig
import io.github.kasuganobot.stream.core.network.runCatchingCancellable
import java.io.File
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Global diagnostic logging facade for PureStream.
 *
 * - Safe to call even before [init] (buffers up to 200 early startup entries in memory and flushes
 *   them into [RollingFileLogger] as soon as [init] runs).
 * - Enforces a strict 3.00 MB (`3,145,728` bytes) maximum rolling disk & export cap via [RollingFileLogger].
 * - Automatically sanitizes all messages and stacktraces via [LogSanitizer].
 * - Installs a chained [Thread.UncaughtExceptionHandler] that flushes fatal crash stacktraces
 *   synchronously to disk (`fsync`) before delegating to the system handler.
 */
object AppLog {

    const val MAX_LOG_BYTES: Int = RollingFileLogger.MAX_LOG_BYTES
    const val LOG_SUBDIR_NAME: String = "logs"
    internal const val HEADER_END_MARKER: String = "========================================"

    private val stateLock = Any()
    private val historyGeneration = AtomicLong()
    internal val logGeneration get() = historyGeneration.get()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Volatile
    private var fileLogger: RollingFileLogger? = null
    private val activeLoggerFlow = MutableStateFlow<RollingFileLogger?>(null)
    private var mirrorSizeJob: Job? = null

    private val preInitIdGen = AtomicLong(0L)
    private val preInitBuffer = ArrayDeque<LogEntry>(200)
    private var preInitSnapshot: List<LogEntry> = emptyList()
    private var preInitDirty: Boolean = false
    private val _preInitLiveEntries = MutableStateFlow<List<LogEntry>>(emptyList())

    /**
     * Zero-allocation lazy [StateFlow] forwarding directly to the active [RollingFileLogger.entries]
     * ONLY while a UI collector (`DiagnosticLogSheet`) is subscribed, and lazily computing
     * synchronous [StateFlow.value] reads on demand.
     */
    @OptIn(ExperimentalCoroutinesApi::class, ExperimentalForInheritanceCoroutinesApi::class)
    val entries: StateFlow<List<LogEntry>> = object : StateFlow<List<LogEntry>> {
        override val value: List<LogEntry>
            get() {
                val logger = fileLogger
                if (logger != null) return logger.entries.value
                return synchronized(stateLock) { currentPreInitSnapshotLocked() }
            }

        override val replayCache: List<List<LogEntry>>
            get() = listOf(value)

        override suspend fun collect(collector: FlowCollector<List<LogEntry>>): Nothing {
            activeLoggerFlow
                .flatMapLatest { logger ->
                    if (logger != null) {
                        logger.entries
                    } else {
                        synchronized(stateLock) {
                            _preInitLiveEntries.value = currentPreInitSnapshotLocked()
                        }
                        _preInitLiveEntries.onSubscription {
                            synchronized(stateLock) {
                                _preInitLiveEntries.value = currentPreInitSnapshotLocked()
                            }
                        }
                    }
                }
                .distinctUntilChanged()
                .collect(collector)
            throw IllegalStateException("StateFlow collection never completes")
        }
    }

    internal val activeLoggerSnapshotAllocationsForTest: Long
        get() = fileLogger?.snapshotAllocationCount?.get() ?: 0L

    private val _totalSizeBytes = MutableStateFlow(0L)
    val totalSizeBytes: StateFlow<Long> = _totalSizeBytes.asStateFlow()

    private fun currentPreInitSnapshotLocked(): List<LogEntry> {
        if (preInitDirty) {
            preInitSnapshot = preInitBuffer.toList()
            preInitDirty = false
        }
        return preInitSnapshot
    }

    @Volatile
    private var environmentBannerLines: List<String> = buildFallbackEnvironmentLines()

    /**
     * Initializes the rolling 3 MB diagnostic logger inside `File(context.filesDir, "logs")`,
     * installs the chained fatal crash handler, and records the startup environment banner.
     */
    fun init(context: Context) {
        val appContext = context.applicationContext ?: context
        val logDir = File(appContext.filesDir, LOG_SUBDIR_NAME)
        val envLines = collectRuntimeEnvironmentLines(appContext)
        val generation = historyGeneration.get()
        val installedNew = attachLogger(logDir = logDir, envLines = envLines, onStartupEntries = { tail ->
            PlaybackDigest.unfinished(tail)?.let { pending ->
                scope.launch(Dispatchers.IO) {
                    val message = PlaybackDigest.exitSummary(appContext, pending)
                    synchronized(stateLock) {
                        if (generation == historyGeneration.get()) i("WatchExit", message)
                    }
                }
            }
        })
        installUncaughtExceptionHandler()
        if (installedNew) {
            i(
                tag = "AppInit",
                msg = "PureStream diagnostic logger initialized (${envLines.joinToString(" | ")})"
            )
        }
    }

    /**
     * Initializes [AppLog] against a specific directory (used by JUnit tests).
     */
    internal fun initForTest(logDir: File, envLines: List<String> = buildFallbackEnvironmentLines()) {
        attachLogger(logDir = logDir, envLines = envLines, replaceExisting = true)
    }

    private fun attachLogger(
        logDir: File,
        envLines: List<String>,
        replaceExisting: Boolean = false,
        onStartupEntries: ((List<LogEntry>) -> Unit)? = null
    ): Boolean {
        val earlySnapshot: List<LogEntry>
        val activeLogger: RollingFileLogger
        synchronized(stateLock) {
            environmentBannerLines = envLines
            val current = fileLogger
            if (current != null && !replaceExisting && current.logDir.absolutePath == logDir.absolutePath) {
                return false
            }
            mirrorSizeJob?.cancel()
            current?.close()

            activeLogger = RollingFileLogger(
                logDir = logDir,
                hydrateInBackground = !replaceExisting,
                onStartupEntries = onStartupEntries
            )
            fileLogger = activeLogger

            earlySnapshot = preInitBuffer.toList()
            preInitBuffer.clear()
            preInitSnapshot = emptyList()
            preInitDirty = false

            _totalSizeBytes.value = activeLogger.totalSizeBytes.value

            mirrorSizeJob = scope.launch {
                activeLogger.totalSizeBytes.collect { bytes ->
                    _totalSizeBytes.value = bytes
                }
            }
        }

        for (early in earlySnapshot) {
            activeLogger.log(
                level = early.level,
                tag = early.tag,
                message = early.message,
                throwable = null,
                timestampMs = early.timestampMs
            )
        }
        activeLoggerFlow.value = activeLogger
        return true
    }

    fun d(tag: String, msg: String, throwable: Throwable? = null) {
        record(LogLevel.DEBUG, tag, msg, throwable)
    }

    fun i(tag: String, msg: String, throwable: Throwable? = null) {
        record(LogLevel.INFO, tag, msg, throwable)
    }

    fun w(tag: String, msg: String, throwable: Throwable? = null) {
        record(LogLevel.WARN, tag, msg, throwable)
    }

    fun e(tag: String, msg: String, throwable: Throwable? = null) {
        record(LogLevel.ERROR, tag, msg, throwable)
    }

    /**
     * Convenience factory so both `DiagnosticHttpInterceptor()` and `AppLog.DiagnosticHttpInterceptor()` compile.
     */
    @Suppress("FunctionName")
    fun DiagnosticHttpInterceptor(): io.github.kasuganobot.stream.core.log.DiagnosticHttpInterceptor {
        return io.github.kasuganobot.stream.core.log.DiagnosticHttpInterceptor()
    }

    private fun record(level: LogLevel, tag: String, msg: String, throwable: Throwable?) {
        val logger = fileLogger
        val entry = if (logger != null) {
            logger.log(level = level, tag = tag, message = msg, throwable = throwable)
        } else {
            recordPreInit(level = level, tag = tag, msg = msg, throwable = throwable)
        }
        if (logger != null) {
            _totalSizeBytes.value = logger.totalSizeBytes.value
        }
        logToAndroidLogcat(entry)
    }

    private fun recordPreInit(
        level: LogLevel,
        tag: String,
        msg: String,
        throwable: Throwable?
    ): LogEntry {
        val now = System.currentTimeMillis()
        val safeTag = LogSanitizer.sanitize(tag.trim().ifEmpty { "PureStream" }).take(48)
        val combined = if (throwable != null) {
            val st = RollingFileLogger.formatStackTrace(throwable)
            if (msg.isBlank()) st else "$msg\n$st"
        } else {
            msg
        }
        val sanitized = LogSanitizer.sanitize(combined)
        val entry = LogEntry(
            id = preInitIdGen.incrementAndGet(),
            timestampMs = now,
            formattedTime = RollingFileLogger.formatTimestamp(now),
            level = level,
            tag = safeTag,
            threadName = LogSanitizer.sanitize(Thread.currentThread().name.ifBlank { "main" }).take(36),
            message = sanitized
        )
        synchronized(stateLock) {
            if (preInitBuffer.size >= 200) {
                preInitBuffer.removeFirst()
            }
            preInitBuffer.addLast(entry)
            if (_preInitLiveEntries.subscriptionCount.value > 0) {
                val snap = preInitBuffer.toList()
                preInitSnapshot = snap
                preInitDirty = false
                _preInitLiveEntries.value = snap
            } else {
                preInitDirty = true
            }
        }
        return entry
    }

    private fun logToAndroidLogcat(entry: LogEntry) {
        val _ = runCatching {
            when (entry.level) {
                LogLevel.DEBUG -> Log.d(entry.tag, entry.message)
                LogLevel.INFO -> Log.i(entry.tag, entry.message)
                LogLevel.WARN -> Log.w(entry.tag, entry.message)
                LogLevel.ERROR -> Log.e(entry.tag, entry.message)
            }
        }
    }

    /**
     * Builds the multi-line diagnostic report header included at the top of exported log files
     * and `paste.debian.net` pastes.
     */
    fun buildDiagnosticHeader(nowMs: Long = System.currentTimeMillis()): String {
        val exportedAt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS Z", Locale.US).format(Date(nowMs))
        val runtime = Runtime.getRuntime()
        val usedHeapMb = (runtime.totalMemory() - runtime.freeMemory()) / (1024 * 1024)
        val maxHeapMb = runtime.maxMemory() / (1024 * 1024)
        val diskBytes = fileLogger?.diskSizeBytes() ?: 0L

        return buildString(512) {
            appendLine("=== PureStream Diagnostic Log Report ===")
            appendLine("ExportedAt: $exportedAt")
            for (line in environmentBannerLines) {
                appendLine(line)
            }
            appendLine("HeapUsage: ${usedHeapMb}MB used / ${maxHeapMb}MB max")
            appendLine("RollingLogDiskBytes: $diskBytes / $MAX_LOG_BYTES bytes (3.00 MB cap)")
            appendLine(HEADER_END_MARKER)
        }
    }

    /**
     * Returns the full diagnostic report (header + rolling logs) as UTF-8 bytes,
     * guaranteed `<= 3,145,728` bytes (`3.00 MB`).
     */
    fun exportLogBytes(includeHeader: Boolean = true): ByteArray {
        val header = if (includeHeader) buildDiagnosticHeader() else ""
        val logger = fileLogger
        if (logger != null) {
            return logger.readCombinedLogBytes(header = header, maxBytes = MAX_LOG_BYTES)
        }
        val fallbackText = buildString {
            if (header.isNotEmpty()) append(header)
            val snapshot = synchronized(stateLock) { preInitBuffer.toList() }
            for (entry in snapshot) {
                append(entry.formatLine())
            }
        }
        val raw = fallbackText.toByteArray(Charsets.UTF_8)
        if (raw.size <= MAX_LOG_BYTES) return raw
        val start = RollingFileLogger.computeCleanLineStartOffset(ByteArray(0), raw, MAX_LOG_BYTES)
        return raw.copyOfRange(start, raw.size)
    }

    /**
     * Returns the full diagnostic report (header + rolling logs) as a UTF-8 String,
     * guaranteed `<= 3,145,728` UTF-8 bytes (`3.00 MB`).
     */
    fun exportLogText(includeHeader: Boolean = true): String {
        return exportLogBytes(includeHeader = includeHeader).toString(Charsets.UTF_8)
    }

    /**
     * Streams the diagnostic report (header + rolling logs) to [outputStream],
     * guaranteed `<= 3,145,728` bytes (`3.00 MB`).
     */
    fun exportToStream(outputStream: OutputStream, includeHeader: Boolean = true): Long {
        val header = if (includeHeader) buildDiagnosticHeader() else ""
        val logger = fileLogger
        if (logger != null) {
            return logger.exportToStream(outputStream = outputStream, header = header, maxBytes = MAX_LOG_BYTES)
        }
        val bytes = exportLogBytes(includeHeader = includeHeader)
        outputStream.write(bytes)
        outputStream.flush()
        return bytes.size.toLong()
    }

    /**
     * Writes the diagnostic report (`<= 3.00 MB`) to an Android SAF document [uri] (zero storage permissions).
     *
     * @return `Result.success(bytesWritten)` on completion.
     */
    suspend fun exportToUri(context: Context, uri: Uri): Result<Long> = withContext(Dispatchers.IO) {
        runCatchingCancellable {
            val stream = openDocumentOutput { mode -> context.contentResolver.openOutputStream(uri, mode) }
                ?: error("无法打开所选日志导出路径")
            stream.use { out ->
                exportToStream(outputStream = out, includeHeader = true)
            }
        }
    }

    /** Local-only, on-demand sharing. Never copy the raw request / room timeline by accident. */
    internal suspend fun playbackDigest(): String = withContext(Dispatchers.IO) {
        val generation = historyGeneration.get()
        val text = fileLogger?.playbackDigest().orEmpty()
        if (text.isEmpty() || generation != historyGeneration.get()) return@withContext ""
        LogSanitizer.sanitize(environmentBannerLines.take(3).joinToString("\n")) + "\n" + text
    }

    /** Public sharing is summary-only by default. An empty digest never falls back to raw logs. */
    internal suspend fun onlineShareText(includeRecentLog: Boolean = false): String {
        if (!includeRecentLog) return playbackDigest()
        return withContext(Dispatchers.IO) { exportLogText(includeHeader = true) }
    }

    /** Suggested default SAF export filename. */
    fun suggestedExportFileName(nowMs: Long = System.currentTimeMillis()): String {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(nowMs))
        return "PureStream_log_$stamp.log"
    }

    fun flush() {
        val logger = fileLogger ?: return
        logger.flush()
        _totalSizeBytes.value = logger.totalSizeBytes.value
    }

    fun clear() {
        synchronized(stateLock) { historyGeneration.incrementAndGet() }
        val logger = fileLogger
        if (logger != null) {
            logger.clear()
            _totalSizeBytes.value = 0L
        } else {
            synchronized(stateLock) {
                preInitBuffer.clear()
                preInitSnapshot = emptyList()
                preInitDirty = false
                _preInitLiveEntries.value = emptyList()
                _totalSizeBytes.value = 0L
            }
        }
    }

    private fun installUncaughtExceptionHandler() {
        synchronized(stateLock) {
            val currentHandler = Thread.getDefaultUncaughtExceptionHandler()
            if (currentHandler !is AppLogUncaughtExceptionHandler) {
                Thread.setDefaultUncaughtExceptionHandler(
                    AppLogUncaughtExceptionHandler(delegate = currentHandler)
                )
            }
        }
    }

    internal fun logFatalCrashSync(thread: Thread, throwable: Throwable) {
        val msg = "FATAL UNCAUGHT EXCEPTION on thread [${thread.name}] (id=${thread.threadIdSafe()})"
        val logger = fileLogger
        if (logger != null) {
            val entry = logger.logSync(
                level = LogLevel.ERROR,
                tag = "CrashHandler",
                message = msg,
                throwable = throwable
            )
            _totalSizeBytes.value = logger.totalSizeBytes.value
            logToAndroidLogcat(entry)
        } else {
            val entry = recordPreInit(LogLevel.ERROR, "CrashHandler", msg, throwable)
            logToAndroidLogcat(entry)
        }
    }

    private class AppLogUncaughtExceptionHandler(
        private val delegate: Thread.UncaughtExceptionHandler?
    ) : Thread.UncaughtExceptionHandler {
        override fun uncaughtException(t: Thread, e: Throwable) {
            try {
                logFatalCrashSync(t, e)
            } catch (_: Throwable) {
                // Never interfere with system crash reporting if disk is completely full or read-only.
            } finally {
                delegate?.uncaughtException(t, e)
            }
        }
    }

    private fun Thread.threadIdSafe(): Long =
        if (Build.VERSION.SDK_INT >= 36) {
            threadId()
        } else {
            @Suppress("DEPRECATION")
            id
        }

    private fun collectRuntimeEnvironmentLines(context: Context): List<String> {
        val pkgName = runCatching { context.packageName }.getOrDefault(BuildConfig.APPLICATION_ID)
        val versionName = BuildConfig.VERSION_NAME
        val versionCode = BuildConfig.VERSION_CODE
        val release = Build.VERSION.RELEASE ?: "unknown"
        val sdkInt = Build.VERSION.SDK_INT
        val manufacturer = Build.MANUFACTURER ?: "unknown"
        val model = Build.MODEL ?: "unknown"
        val abis = runCatching { Build.SUPPORTED_ABIS?.joinToString(", ").orEmpty() }
            .getOrDefault("")
            .ifBlank { System.getProperty("os.arch").orEmpty() }
        val pageSizeBytes = queryKernelPageSizeBytes()
        val maxHeapMb = Runtime.getRuntime().maxMemory() / (1024 * 1024)
        val cpuCores = Runtime.getRuntime().availableProcessors()

        return listOf(
            "App: PureStream v$versionName (code=$versionCode, pkg=$pkgName, build=${BuildConfig.BUILD_TYPE})",
            "Android: $release (SDK $sdkInt)",
            "Device: $manufacturer $model | ABIs: $abis",
            "KernelPageSize: ${pageSizeBytes}B (${pageSizeBytes / 1024}KB) | CPUCores: $cpuCores | MaxHeap: ${maxHeapMb}MB"
        )
    }

    private fun buildFallbackEnvironmentLines(): List<String> {
        val maxHeapMb = Runtime.getRuntime().maxMemory() / (1024 * 1024)
        val cpuCores = Runtime.getRuntime().availableProcessors()
        val arch = System.getProperty("os.arch").orEmpty().ifBlank { "unknown" }
        return listOf(
            "App: PureStream v${BuildConfig.VERSION_NAME} (code=${BuildConfig.VERSION_CODE}, build=${BuildConfig.BUILD_TYPE})",
            "RuntimeArch: $arch | CPUCores: $cpuCores | MaxHeap: ${maxHeapMb}MB"
        )
    }

    private fun queryKernelPageSizeBytes(): Long {
        return runCatching {
            val size = Os.sysconf(OsConstants._SC_PAGESIZE)
            if (size > 0L) size else 4096L
        }.getOrDefault(4096L)
    }
}
