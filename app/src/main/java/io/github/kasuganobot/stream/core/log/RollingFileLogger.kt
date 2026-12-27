package io.github.kasuganobot.stream.core.log

import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.PrintWriter
import java.io.RandomAccessFile
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.onSubscription

enum class LogLevel(val shortCode: String, val label: String, val priority: Int) {
    DEBUG("D", "DEBUG", 1),
    INFO("I", "INFO", 2),
    WARN("W", "WARN", 3),
    ERROR("E", "ERROR", 4);

    companion object {
        fun fromShortCode(code: String): LogLevel = when (code) {
            "D" -> DEBUG
            "I" -> INFO
            "W" -> WARN
            "E" -> ERROR
            else -> INFO
        }
    }
}

data class LogEntry(
    val id: Long,
    val timestampMs: Long,
    val formattedTime: String,
    val level: LogLevel,
    val tag: String,
    val threadName: String,
    val message: String
) {
    fun formatLine(): String {
        val cleanMsg = message.replace("\r\n", "\n").trimEnd('\n', '\r')
        return "$formattedTime ${level.shortCode}/$tag [$threadName]: $cleanMsg\n"
    }
}

/**
 * High-throughput, strict 3 MB rolling diagnostic file logger.
 *
 * Disk Layout:
 * - `purestream_current.log` (max 1.5 MB = 1,572,864 bytes)
 * - `purestream_prev.log`    (max 1.5 MB = 1,572,864 bytes)
 *
 * Invariants:
 * 1. `prev.length + current.length <= 3,145,728` bytes (3.00 MB) on disk at ALL times via O(1) rotation.
 * 2. Every logged tag, message, and stacktrace is scrubbed by [LogSanitizer] before touching RAM or disk.
 * 3. `readCombinedLogBytes` / `exportToStream` trims oldest lines on a clean UTF-8 newline (`0x0A`)
 *    boundary whenever `headerBytes + prevBytes + currentBytes > 3,145,728` bytes, so exported output
 *    never exceeds 3 MB and never splits multi-byte UTF-8 characters.
 * 4. Maintains an in-memory reactive ring buffer (`entries: StateFlow<List<LogEntry>>`, last 160 entries)
 *    plus `totalSizeBytes: StateFlow<Long>` for zero-polling UI rendering.
 */
class RollingFileLogger(
    val logDir: File,
    private val ringBufferCapacity: Int = DEFAULT_RING_BUFFER_CAPACITY,
    private val asyncDiskWrites: Boolean = true,
    private val hydrateInBackground: Boolean = false,
    private val monotonicNanos: () -> Long = System::nanoTime,
    private val onStartupEntries: ((List<LogEntry>) -> Unit)? = null
) : java.io.Closeable {
    val currentFile: File = File(logDir, CURRENT_FILE_NAME)
    val prevFile: File = File(logDir, PREV_FILE_NAME)

    private val idGenerator = AtomicLong(0L)
    private val ringLock = Any()
    private val ringBuffer = ArrayDeque<LogEntry>(ringBufferCapacity + 1)
    private var cachedSnapshot: List<LogEntry> = emptyList()
    private var snapshotDirty: Boolean = false
    private var historyCleared = false
    internal val snapshotAllocationCount = AtomicLong(0L)

    private val fileLock = Any()
    private val writeQueue = LinkedBlockingQueue<ByteArray>(WRITE_QUEUE_CAPACITY)
    private val drainScheduled = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    @Volatile private var lastDiskFailureNanos: Long? = null

    private fun diskWritesSuspended(): Boolean {
        val failedAt = lastDiskFailureNanos ?: return false
        return monotonicNanos() - failedAt < WRITE_RETRY_NANOS
    }

    private var fileOutputStream: FileOutputStream? = null
    private var bufferedOutput: BufferedOutputStream? = null
    private var prevBytesCount: Long = 0L
    private var currentBytesCount: Long = 0L

    private val _liveEntries = MutableStateFlow<List<LogEntry>>(emptyList())

    /**
     * Zero-allocation lazy [StateFlow] view over the in-memory ring buffer:
     * - Allocates `ringBuffer.toList()` during [log] ONLY when `_liveEntries.subscriptionCount.value > 0`
     *   (i.e. while `DiagnosticLogSheet` is open).
     * - Lazily computes and caches `ringBuffer.toList()` under [ringLock] when [value] is queried synchronously.
     */
    @OptIn(ExperimentalForInheritanceCoroutinesApi::class)
    val entries: StateFlow<List<LogEntry>> = object : StateFlow<List<LogEntry>> {
        override val value: List<LogEntry>
            get() = synchronized(ringLock) { currentSnapshotLocked() }

        override val replayCache: List<List<LogEntry>>
            get() = listOf(value)

        override suspend fun collect(collector: FlowCollector<List<LogEntry>>): Nothing {
            synchronized(ringLock) {
                _liveEntries.value = currentSnapshotLocked()
            }
            _liveEntries.onSubscription {
                synchronized(ringLock) {
                    _liveEntries.value = currentSnapshotLocked()
                }
            }.collect(collector)
        }
    }

    private val _totalSizeBytes = MutableStateFlow(0L)
    val totalSizeBytes: StateFlow<Long> = _totalSizeBytes.asStateFlow()

    private fun currentSnapshotLocked(): List<LogEntry> {
        if (snapshotDirty) {
            snapshotAllocationCount.incrementAndGet()
            cachedSnapshot = ringBuffer.toList()
            snapshotDirty = false
        }
        return cachedSnapshot
    }

    private val writerExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "PureStream-LogWriter").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY - 1
        }
    }

    init {
        initializeStorageAndHydrate()
    }

    fun log(
        level: LogLevel,
        tag: String,
        message: String,
        throwable: Throwable? = null,
        timestampMs: Long = System.currentTimeMillis()
    ): LogEntry = recordInternal(
        level = level,
        tag = tag,
        message = message,
        throwable = throwable,
        timestampMs = timestampMs,
        forceSync = !asyncDiskWrites
    )

    /**
     * Synchronously writes and fsyncs an entry to disk (used for fatal uncaught crash persistence).
     */
    fun logSync(
        level: LogLevel,
        tag: String,
        message: String,
        throwable: Throwable? = null,
        timestampMs: Long = System.currentTimeMillis()
    ): LogEntry = recordInternal(
        level = level,
        tag = tag,
        message = message,
        throwable = throwable,
        timestampMs = timestampMs,
        forceSync = true
    )

    private fun recordInternal(
        level: LogLevel,
        tag: String,
        message: String,
        throwable: Throwable?,
        timestampMs: Long,
        forceSync: Boolean
    ): LogEntry {
        val safeTag = LogSanitizer.sanitize(tag.trim().ifEmpty { "PureStream" })
            .replace(' ', '_')
            .take(48)
        val combinedRaw = if (throwable != null) {
            val stackText = formatStackTrace(throwable)
            if (message.isBlank()) stackText else "$message\n$stackText"
        } else {
            message
        }
        val sanitizedMessage = LogSanitizer.sanitize(combinedRaw)
        val formattedTime = formatTimestamp(timestampMs)
        val threadName = LogSanitizer.sanitize(Thread.currentThread().name.ifBlank { "thread" }).take(36)

        val entry: LogEntry
        synchronized(ringLock) {
            entry = LogEntry(
                id = idGenerator.incrementAndGet(),
                timestampMs = timestampMs,
                formattedTime = formattedTime,
                level = level,
                tag = safeTag,
                threadName = threadName,
                message = sanitizedMessage
            )
            if (ringBuffer.size >= ringBufferCapacity) {
                ringBuffer.removeFirst()
            }
            ringBuffer.addLast(entry)
            if (_liveEntries.subscriptionCount.value > 0) {
                snapshotAllocationCount.incrementAndGet()
                val snapshot = ringBuffer.toList()
                cachedSnapshot = snapshot
                snapshotDirty = false
                _liveEntries.value = snapshot
            } else {
                snapshotDirty = true
            }
        }

        if (closed.get() || diskWritesSuspended()) return entry

        val recordBytes = clampSingleRecordBytes(entry.formatLine().toByteArray(Charsets.UTF_8))

        if (forceSync) {
            synchronized(fileLock) {
                drainAndFlushLocked(syncFd = true, immediate = recordBytes)
            }
        } else {
            while (!writeQueue.offer(recordBytes)) {
                // Queue is full under heavy burst: help drain immediately so zero entries are dropped.
                flush()
            }
            scheduleBackgroundDrain()
        }

        return entry
    }

    /**
     * Flushes all queued entries to the rolling log segments on disk.
     */
    fun flush(syncFd: Boolean = false) {
        synchronized(fileLock) {
            drainAndFlushLocked(syncFd)
        }
    }

    /**
     * Returns the exact current byte count on disk (`purestream_prev.log` + `purestream_current.log`)
     * after flushing pending queued entries. Always `<= MAX_LOG_BYTES` (3,145,728).
     */
    fun diskSizeBytes(): Long {
        synchronized(fileLock) {
            drainAndFlushLocked(syncFd = false)
            val prevLen = segmentBytes(prevFile)
            val currLen = segmentBytes(currentFile)
            val total = prevLen + currLen
            _totalSizeBytes.value = total
            return total
        }
    }

    /**
     * Exports `[header] + rolling logs` as a UTF-8 byte array strictly capped at `<= MAX_LOG_BYTES`
     * (3,145,728 bytes), trimming oldest lines on a clean UTF-8 newline boundary if needed.
     */
    fun readCombinedLogBytes(header: String = "", maxBytes: Int = MAX_LOG_BYTES): ByteArray {
        val out = ByteArrayOutputStream(minOf(maxBytes, 64 * 1024))
        exportToStream(out, header = header, maxBytes = maxBytes)
        return out.toByteArray()
    }

    /**
     * Exports `[header] + rolling logs` as a UTF-8 String strictly capped at `<= MAX_LOG_BYTES` UTF-8 bytes.
     */
    fun readCombinedLogText(header: String = "", maxBytes: Int = MAX_LOG_BYTES): String {
        return readCombinedLogBytes(header = header, maxBytes = maxBytes).toString(Charsets.UTF_8)
    }

    private inline fun <T> withSnapshot(block: (File) -> T): T =
        withLogTempFile(logDir, "ps_log_raw_") { rawSnapshot ->
            copySegmentsTo(rawSnapshot)
            block(rawSnapshot)
        }

    private fun copySegmentsTo(rawSnapshot: File) {
        synchronized(fileLock) {
            drainAndFlushLocked(syncFd = false)
            val copyBuf = ByteArray(IO_BUFFER_BYTES)
            FileOutputStream(rawSnapshot).use { out ->
                for (segment in arrayOf(prevFile, currentFile)) {
                    if (segmentBytes(segment) <= 0L) continue
                    FileInputStream(segment).use { inp ->
                        while (true) {
                            val read = inp.read(copyBuf)
                            if (read <= 0) break
                            out.write(copyBuf, 0, read)
                        }
                    }
                }
            }
        }
    }

    internal fun playbackDigest(): String =
        withSnapshot { rawSnapshot ->
            val digest = PlaybackDigest()
            BufferedReader(InputStreamReader(FileInputStream(rawSnapshot), Charsets.UTF_8), IO_BUFFER_BYTES).use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    digest.collect(line)
                }
            }
            LogSanitizer.sanitize(digest.render())
        }

    /**
     * Streams `[header] + rolling logs` into [outputStream] using disk-backed line streaming
     * (peak heap ~48 KiB instead of ~18 MiB) while guaranteeing total bytes written is strictly
     * `<= maxBytes` (default `3,145,728` bytes = 3 MB) and oldest trimmed entries are cut cleanly
     * on a UTF-8 newline (`0x0A`) boundary.
     *
     * @return exact number of bytes written to [outputStream].
     */
    fun exportToStream(
        outputStream: OutputStream,
        header: String = "",
        maxBytes: Int = MAX_LOG_BYTES
    ): Long {
        require(maxBytes > 0) { "maxBytes must be positive" }

        return withSnapshot { rawSnapshot ->
            withLogTempFile(logDir, "ps_log_san_") { sanitizedTemp ->
                exportSnapshot(rawSnapshot, sanitizedTemp, outputStream, header, maxBytes)
            }
        }
    }

    private fun exportSnapshot(
        rawSnapshot: File,
        sanitizedTemp: File,
        outputStream: OutputStream,
        header: String,
        maxBytes: Int
    ): Long {
        val digest = if (header.contains(AppLog.HEADER_END_MARKER)) PlaybackDigest() else null
        var sanitizedTotalBytes = 0L

        BufferedReader(InputStreamReader(FileInputStream(rawSnapshot), Charsets.UTF_8), IO_BUFFER_BYTES).use { reader ->
            BufferedOutputStream(FileOutputStream(sanitizedTemp), IO_BUFFER_BYTES).use { tempOut ->
                while (true) {
                    val line = reader.readLine() ?: break
                    val safeLine = LogSanitizer.sanitize(line)
                    digest?.collect(safeLine)
                    val lineBytes = safeLine.toByteArray(Charsets.UTF_8)
                    tempOut.write(lineBytes)
                    tempOut.write('\n'.code)
                    sanitizedTotalBytes += lineBytes.size + 1L
                }
                tempOut.flush()
            }
        }
        rawSnapshot.delete()

        val normalizedHeader = when {
            header.isEmpty() -> ""
            header.endsWith("\n") -> LogSanitizer.sanitize(header)
            else -> "${LogSanitizer.sanitize(header)}\n"
        }
        val summary = digest?.render().orEmpty()
        val enriched = if (summary.isNotEmpty() && summary.length * 3 + normalizedHeader.length * 3 < maxBytes) {
            normalizedHeader.replaceFirst(AppLog.HEADER_END_MARKER, summary + AppLog.HEADER_END_MARKER)
        } else normalizedHeader
        val headerBytes = enriched.toByteArray(Charsets.UTF_8)
        if (headerBytes.size >= maxBytes) {
            val clippedHeader = trimPrefixUtf8Safe(headerBytes, headerBytes.size - maxBytes)
            outputStream.write(clippedHeader)
            outputStream.flush()
            return clippedHeader.size.toLong()
        }

        var written = 0L
        if (headerBytes.isNotEmpty()) {
            outputStream.write(headerBytes)
            written += headerBytes.size
        }

        val budgetForLogs = (maxBytes - headerBytes.size).toLong()
        if (sanitizedTotalBytes == 0L || budgetForLogs <= 0L) {
            outputStream.flush()
            return written
        }

        val startOffset = computeCleanFileLineStartOffset(
            file = sanitizedTemp,
            totalBytes = sanitizedTotalBytes,
            budgetBytes = budgetForLogs
        )

        RandomAccessFile(sanitizedTemp, "r").use { raf ->
            if (startOffset > 0L) {
                raf.seek(startOffset)
            }
            val copyBuf = ByteArray(IO_BUFFER_BYTES)
            while (true) {
                val read = raf.read(copyBuf)
                if (read <= 0) break
                outputStream.write(copyBuf, 0, read)
                written += read
            }
        }

        outputStream.flush()
        return written
    }

    private fun computeCleanFileLineStartOffset(
        file: File,
        totalBytes: Long,
        budgetBytes: Long
    ): Long {
        if (budgetBytes <= 0L) return totalBytes
        if (totalBytes <= budgetBytes) return 0L

        val minOffset = totalBytes - budgetBytes
        RandomAccessFile(file, "r").use { raf ->
            if (minOffset > 0L) {
                raf.seek(minOffset - 1L)
                if (raf.read() == '\n'.code) {
                    return minOffset
                }
            }
            raf.seek(minOffset)
            var pos = minOffset
            val scanBuf = ByteArray(IO_BUFFER_BYTES)
            while (pos < totalBytes - 1L) {
                val toRead = minOf(scanBuf.size.toLong(), (totalBytes - 1L) - pos).toInt()
                val read = raf.read(scanBuf, 0, toRead)
                if (read <= 0) break
                for (i in 0 until read) {
                    if (scanBuf[i] == '\n'.code.toByte()) {
                        return pos + i + 1L
                    }
                }
                pos += read
            }
            // Fallback for a single giant line without intermediate newlines: advance past UTF-8 continuation bytes.
            raf.seek(minOffset)
            var utf8Safe = minOffset
            while (utf8Safe < totalBytes) {
                val b = raf.read()
                if (b < 0 || (b and 0xC0) != 0x80) break
                utf8Safe++
            }
            return utf8Safe
        }
    }

    /**
     * Clears both rolling disk segments and the in-memory recent ring buffer.
     */
    fun clear() {
        synchronized(fileLock) {
            writeQueue.clear()
            lastDiskFailureNanos = null
            closeStreamLocked()
            if (prevFile.exists()) prevFile.delete()
            if (currentFile.exists()) currentFile.delete()
            prevBytesCount = 0L
            currentBytesCount = 0L
            _totalSizeBytes.value = 0L
        }
        synchronized(ringLock) {
            historyCleared = true
            ringBuffer.clear()
            cachedSnapshot = emptyList()
            snapshotDirty = false
            _liveEntries.value = emptyList()
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        flush(syncFd = false)
        synchronized(fileLock) {
            closeStreamLocked()
        }
        writerExecutor.shutdown()
    }

    private fun scheduleBackgroundDrain() {
        if (closed.get()) return
        if (drainScheduled.compareAndSet(false, true)) {
            try {
                writerExecutor.execute {
                    try {
                        synchronized(fileLock) {
                            drainAndFlushLocked(syncFd = false)
                        }
                    } finally {
                        drainScheduled.set(false)
                        if (writeQueue.isNotEmpty() && !closed.get()) {
                            scheduleBackgroundDrain()
                        }
                    }
                }
            } catch (_: Throwable) {
                drainScheduled.set(false)
            }
        }
    }

    // Diagnostics must never terminate playback when storage is unavailable. Keep the
    // in-memory ring, drop the failed batch, and retry only on a later log event.
    private fun drainAndFlushLocked(syncFd: Boolean, immediate: ByteArray? = null) {
        if (diskWritesSuspended()) {
            writeQueue.clear()
            return
        }
        try {
            while (true) {
                val next = writeQueue.poll() ?: break
                writeRecordLocked(next)
            }
            if (immediate != null) writeRecordLocked(immediate)
            flushStreamLocked(syncFd)
            lastDiskFailureNanos = null
        } catch (_: IOException) {
            suspendDiskWritesLocked()
        } catch (_: SecurityException) {
            suspendDiskWritesLocked()
        }
    }

    private fun suspendDiskWritesLocked() {
        lastDiskFailureNanos = monotonicNanos()
        writeQueue.clear()
        // A flush can fail after a partial write. Do not replay the buffered bytes.
        val output = fileOutputStream
        bufferedOutput = null
        fileOutputStream = null
        val _ = runCatching { output?.close() }
        prevBytesCount = segmentBytes(prevFile)
        currentBytesCount = segmentBytes(currentFile)
        _totalSizeBytes.value = prevBytesCount + currentBytesCount
    }

    private fun segmentBytes(file: File): Long = try {
        if (file.isFile) file.length() else 0L
    } catch (_: SecurityException) {
        0L
    }

    private fun writeRecordLocked(bytes: ByteArray) {
        if (bytes.isEmpty()) return
        if (!logDir.exists()) {
            logDir.mkdirs()
        }
        if (currentBytesCount + bytes.size > SEGMENT_MAX_BYTES) {
            rotateSegmentsLocked()
        }
        val out = ensureOutputStreamLocked()
        out.write(bytes)
        currentBytesCount += bytes.size
        _totalSizeBytes.value = prevBytesCount + currentBytesCount
    }

    /**
     * O(1) two-segment rolling rotation:
     * closes `purestream_current.log`, deletes `purestream_prev.log`, renames `current` -> `prev`,
     * and opens a fresh `purestream_current.log`.
     */
    private fun rotateSegmentsLocked() {
        flushStreamLocked(syncFd = false)
        closeStreamLocked()

        if (prevFile.exists()) {
            prevFile.delete()
        }
        if (currentFile.exists() && currentFile.length() > 0L) {
            val renamed = currentFile.renameTo(prevFile)
            if (!renamed) {
                currentFile.copyTo(prevFile, overwrite = true)
                if (!currentFile.delete()) throw IOException("Failed to rotate the current log")
            }
        } else if (currentFile.exists()) {
            currentFile.delete()
        }

        prevBytesCount = segmentBytes(prevFile)
        currentBytesCount = 0L
        _totalSizeBytes.value = prevBytesCount
    }

    private fun ensureOutputStreamLocked(): BufferedOutputStream {
        val existing = bufferedOutput
        if (existing != null) return existing
        if (!logDir.exists()) {
            logDir.mkdirs()
        }
        val fos = FileOutputStream(currentFile, true)
        val bos = BufferedOutputStream(fos, IO_BUFFER_BYTES)
        fileOutputStream = fos
        bufferedOutput = bos
        return bos
    }

    private fun flushStreamLocked(syncFd: Boolean) {
        bufferedOutput?.flush()
        if (syncFd) fileOutputStream?.fd?.sync()
        _totalSizeBytes.value = prevBytesCount + currentBytesCount
    }

    private fun closeStreamLocked() {
        val _ = runCatching { bufferedOutput?.flush() }
        val _ = runCatching { bufferedOutput?.close() }
        val _ = runCatching { fileOutputStream?.close() }
        bufferedOutput = null
        fileOutputStream = null
    }

    private fun initializeStorageAndHydrate() {
        synchronized(fileLock) {
            if (!logDir.exists()) {
                logDir.mkdirs()
            }
            // Only stale snapshots can survive process death. Other processes may still
            // be exporting to this directory, so leave recent files alone.
            val staleBefore = System.currentTimeMillis() - 24 * 60 * 60_000L
            logDir.listFiles()?.forEach { file ->
                if ((file.name.startsWith("ps_log_raw_") || file.name.startsWith("ps_log_san_")) &&
                    file.name.endsWith(".tmp") && file.isFile && file.lastModified() < staleBefore
                ) {
                    file.delete()
                }
            }
            enforceSegmentCapOnDiskLocked(prevFile)
            enforceSegmentCapOnDiskLocked(currentFile)
            prevBytesCount = segmentBytes(prevFile)
            currentBytesCount = segmentBytes(currentFile)
            _totalSizeBytes.value = prevBytesCount + currentBytesCount

            val tailText = readStartupTailTextLocked(HYDRATE_TAIL_BYTES)
            if (tailText.isEmpty()) return
            // Capture a bounded tail before the first write. Rechecking historical
            // credentials and parsing stack traces should not block Application.onCreate.
            if (hydrateInBackground) writerExecutor.execute { hydrate(tailText) } else hydrate(tailText)
        }
    }

    private fun hydrate(tailText: String) {
        val parsed = parseHydratedEntries(LogSanitizer.sanitize(tailText), ringBufferCapacity)
        if (parsed.isEmpty()) return
        synchronized(ringLock) {
            if (historyCleared || closed.get()) return
            for (item in parsed.asReversed()) {
                if (ringBuffer.size >= ringBufferCapacity) break
                ringBuffer.addFirst(item)
            }
            snapshotDirty = true
            if (_liveEntries.subscriptionCount.value > 0) _liveEntries.value = currentSnapshotLocked()
        }
        onStartupEntries?.invoke(parsed)
    }

    private fun enforceSegmentCapOnDiskLocked(file: File) {
        if (!file.exists()) return
        val len = file.length()
        if (len <= SEGMENT_MAX_BYTES) return
        val _ = runCatching {
            val raw = file.readBytes()
            val start = computeCleanLineStartOffset(
                prevBytes = ByteArray(0),
                currentBytes = raw,
                budgetBytes = SEGMENT_MAX_BYTES
            )
            val trimmed = raw.copyOfRange(start, raw.size)
            file.writeBytes(trimmed)
        }
    }

    private fun readStartupTailTextLocked(maxTailBytes: Int): String {
        // One extra byte tells us whether we landed at a line boundary.
        val currentSize = minOf(currentBytesCount, maxTailBytes + 1L).toInt()
        val prevSize = minOf(prevBytesCount, maxTailBytes + 1L - currentSize).toInt()
        val bytes = ByteArray(prevSize + currentSize)
        fun readTail(file: File, size: Int, offset: Int) {
            if (size == 0) return
            RandomAccessFile(file, "r").use {
                it.seek(it.length() - size)
                it.readFully(bytes, offset, size)
            }
        }
        return runCatching {
            readTail(prevFile, prevSize, 0)
            readTail(currentFile, currentSize, prevSize)
            val start = computeCleanLineStartOffset(ByteArray(0), bytes, maxTailBytes)
            String(bytes, start, bytes.size - start, Charsets.UTF_8)
        }.getOrDefault("")
    }

    private fun parseHydratedEntries(tailText: String, limit: Int): List<LogEntry> {
        val parsed = ArrayList<LogEntry>(minOf(limit, 128))
        var pendingTime = ""
        var pendingLevel = LogLevel.INFO
        var pendingTag = ""
        var pendingThread = ""
        val pendingMsg = StringBuilder()
        var hasPending = false

        fun flushPending() {
            if (!hasPending) return
            parsed.add(
                LogEntry(
                    id = idGenerator.incrementAndGet(),
                    timestampMs = 0L,
                    formattedTime = pendingTime,
                    level = pendingLevel,
                    tag = pendingTag,
                    threadName = pendingThread,
                    message = pendingMsg.toString()
                )
            )
            pendingMsg.setLength(0)
            hasPending = false
        }

        for (line in tailText.lineSequence()) {
            val match = LOG_LINE_HEADER_REGEX.matchEntire(line)
            if (match != null) {
                flushPending()
                pendingTime = match.groupValues[1]
                pendingLevel = LogLevel.fromShortCode(match.groupValues[2])
                pendingTag = match.groupValues[3]
                pendingThread = match.groupValues[4]
                pendingMsg.append(match.groupValues[5])
                hasPending = true
            } else if (hasPending && line.isNotEmpty()) {
                pendingMsg.append('\n').append(line)
            }
        }
        flushPending()

        return if (parsed.size <= limit) parsed else parsed.subList(parsed.size - limit, parsed.size)
    }

    companion object {
        const val MAX_LOG_BYTES: Int = 3 * 1024 * 1024 // 3_145_728 bytes (3.00 MB)
        const val SEGMENT_MAX_BYTES: Int = MAX_LOG_BYTES / 2 // 1_572_864 bytes (1.50 MB)
        const val CURRENT_FILE_NAME: String = "purestream_current.log"
        const val PREV_FILE_NAME: String = "purestream_prev.log"
        const val DEFAULT_RING_BUFFER_CAPACITY: Int = 160

        private const val WRITE_QUEUE_CAPACITY: Int = 512
        private const val WRITE_RETRY_NANOS = 5_000_000_000L
        private const val IO_BUFFER_BYTES: Int = 16 * 1024
        private const val HYDRATE_TAIL_BYTES: Int = 256 * 1024

        private val LOG_LINE_HEADER_REGEX = Regex(
            pattern = """^(\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}\.\d{3}) ([DIWE])/([^\s]+) \[([^\]]+)]: (.*)$"""
        )

        private val timestampFormatThreadLocal = object : ThreadLocal<SimpleDateFormat>() {
            override fun initialValue(): SimpleDateFormat =
                SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
        }

        internal fun formatTimestamp(timestampMs: Long): String {
            val fmt = timestampFormatThreadLocal.get()
                ?: SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
            return fmt.format(Date(timestampMs))
        }

        internal fun formatStackTrace(throwable: Throwable): String {
            val sw = StringWriter(512)
            PrintWriter(sw).use { pw ->
                throwable.printStackTrace(pw)
                pw.flush()
            }
            return sw.toString().trimEnd('\r', '\n')
        }

        /**
         * Ensures a single entry's UTF-8 byte payload never exceeds [SEGMENT_MAX_BYTES] and always
         * ends with `\n` on a valid UTF-8 character boundary.
         */
        internal fun clampSingleRecordBytes(raw: ByteArray, maxSegmentBytes: Int = SEGMENT_MAX_BYTES): ByteArray {
            if (raw.size <= maxSegmentBytes) {
                return if (raw.isNotEmpty() && raw[raw.size - 1] == '\n'.code.toByte()) {
                    raw
                } else {
                    raw + byteArrayOf('\n'.code.toByte())
                }
            }
            val suffix = "\n...[entry truncated]...\n".toByteArray(Charsets.UTF_8)
            var keepEnd = (maxSegmentBytes - suffix.size).coerceAtLeast(0)
            // Backtrack to the lead byte of any split UTF-8 sequence so [0, keepEnd) ends on a clean char boundary.
            while (keepEnd > 0 && keepEnd < raw.size && (raw[keepEnd].toInt() and 0xC0) == 0x80) {
                keepEnd--
            }
            val out = ByteArray(keepEnd + suffix.size)
            System.arraycopy(raw, 0, out, 0, keepEnd)
            System.arraycopy(suffix, 0, out, keepEnd, suffix.size)
            return out
        }

        /**
         * Computes the first byte index in virtual concatenation `[prevBytes + currentBytes]`
         * such that:
         * 1. `(prevBytes.size + currentBytes.size) - startOffset <= budgetBytes`
         * 2. `startOffset` begins immediately after a `0x0A` (`\n`) newline byte (clean UTF-8 line boundary).
         */
        internal fun computeCleanLineStartOffset(
            prevBytes: ByteArray,
            currentBytes: ByteArray,
            budgetBytes: Int
        ): Int {
            val total = prevBytes.size + currentBytes.size
            if (budgetBytes <= 0) return total
            if (total <= budgetBytes) return 0

            fun byteAt(index: Int): Byte {
                return if (index < prevBytes.size) {
                    prevBytes[index]
                } else {
                    currentBytes[index - prevBytes.size]
                }
            }

            val minOffset = total - budgetBytes
            // If the byte right before minOffset is already '\n', minOffset is already a clean line start!
            if (minOffset > 0 && byteAt(minOffset - 1) == '\n'.code.toByte()) {
                return minOffset
            }

            // Scan forward to the next '\n' before the final trailing newline.
            var idx = minOffset
            while (idx < total - 1) {
                if (byteAt(idx) == '\n'.code.toByte()) {
                    return idx + 1
                }
                idx++
            }

            // Fallback when a single giant line without intermediate newlines exceeds budgetBytes:
            // advance past any UTF-8 continuation bytes (10xxxxxx) to preserve valid UTF-8.
            var utf8Safe = minOffset
            while (utf8Safe < total && (byteAt(utf8Safe).toInt() and 0xC0) == 0x80) {
                utf8Safe++
            }
            return utf8Safe
        }

        private fun trimPrefixUtf8Safe(bytes: ByteArray, minDrop: Int): ByteArray {
            if (minDrop <= 0) return bytes
            if (minDrop >= bytes.size) return ByteArray(0)
            var idx = minDrop
            while (idx < bytes.size && (bytes[idx].toInt() and 0xC0) == 0x80) {
                idx++
            }
            return bytes.copyOfRange(idx, bytes.size)
        }
    }
}


internal inline fun <T> withLogTempFile(directory: File, prefix: String, block: (File) -> T): T {
    if (!directory.exists()) directory.mkdirs()
    val temporary = File.createTempFile(prefix, ".tmp", directory)
    try {
        return block(temporary)
    } finally {
        temporary.delete()
    }
}
