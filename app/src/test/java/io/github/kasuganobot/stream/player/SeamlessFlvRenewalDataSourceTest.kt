package io.github.kasuganobot.stream.player

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import io.github.kasuganobot.stream.core.log.DiagnosticHttpInterceptor
import io.github.kasuganobot.stream.core.log.LogLevel
import io.github.kasuganobot.stream.core.log.RollingFileLogger
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.model.PlayableStream
import io.github.kasuganobot.stream.core.model.StreamCandidateUrl
import io.github.kasuganobot.stream.core.model.StreamFormat
import io.github.kasuganobot.stream.core.model.StreamLine
import io.github.kasuganobot.stream.core.model.StreamQuality
import io.github.kasuganobot.stream.core.network.NetworkClientFactory
import io.github.kasuganobot.stream.recorder.LiveStreamRecorder
import okhttp3.Call
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import sun.misc.Unsafe
import java.io.ByteArrayOutputStream
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

@OptIn(UnstableApi::class)
class SeamlessFlvRenewalDataSourceTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Suppress("DEPRECATION")
    private fun testDataSpec(headers: Map<String, String> = emptyMap()): DataSpec {
        val field = Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible = true }
        val unsafe = field.get(null) as Unsafe
        val spec = unsafe.allocateInstance(DataSpec::class.java) as DataSpec
        val headersField = DataSpec::class.java.getDeclaredField("httpRequestHeaders")
        unsafe.putObject(spec, unsafe.objectFieldOffset(headersField), headers)
        return spec
    }

    private fun flvHeader(): ByteArray = ByteBuffer.allocate(13).apply {
        put('F'.code.toByte())
        put('L'.code.toByte())
        put('V'.code.toByte())
        put(1)
        put(5)
        putInt(9)
        putInt(0)
    }.array()

    private fun makeFlvTag(type: Int, timestampMs: Long, data: ByteArray): ByteArray {
        val size = data.size
        val out = ByteArray(11 + size + 4)
        out[0] = (type and 0x1F).toByte()
        out[1] = ((size ushr 16) and 0xFF).toByte()
        out[2] = ((size ushr 8) and 0xFF).toByte()
        out[3] = (size and 0xFF).toByte()
        out[4] = ((timestampMs ushr 16) and 0xFF).toByte()
        out[5] = ((timestampMs ushr 8) and 0xFF).toByte()
        out[6] = (timestampMs and 0xFF).toByte()
        out[7] = ((timestampMs ushr 24) and 0xFF).toByte()
        System.arraycopy(data, 0, out, 11, size)
        val prevSize = 11 + size
        out[11 + size] = ((prevSize ushr 24) and 0xFF).toByte()
        out[11 + size + 1] = ((prevSize ushr 16) and 0xFF).toByte()
        out[11 + size + 2] = ((prevSize ushr 8) and 0xFF).toByte()
        out[11 + size + 3] = (prevSize and 0xFF).toByte()
        return out
    }

    private fun makeAvcTag(timestampMs: Long, keyframe: Boolean, seqHeader: Boolean = false): ByteArray {
        val frameByte = if (keyframe) 0x17.toByte() else 0x27.toByte()
        return if (seqHeader) {
            makeFlvTag(FlvConstants.TAG_VIDEO, timestampMs, byteArrayOf(frameByte, 0x00, 0x01, 0x64))
        } else {
            makeFlvTag(FlvConstants.TAG_VIDEO, timestampMs, byteArrayOf(frameByte, 0x01, 0, 0, 0, 0x65))
        }
    }

    private fun streamingResponse(request: Request, chunks: LinkedBlockingQueue<ByteArray>): Response {
        val source = object : Source {
            override fun read(sink: Buffer, byteCount: Long): Long {
                val next = try {
                    chunks.take()
                } catch (e: InterruptedException) {
                    // Intentionally mirrors JDK/Okio interrupt behavior for blocking socket streams
                    throw InterruptedIOException("thread interrupted").apply { initCause(e) }
                }
                if (next.isEmpty()) return -1L
                sink.write(next)
                return next.size.toLong()
            }

            override fun timeout(): Timeout = Timeout.NONE
            override fun close() {
                chunks.offer(ByteArray(0))
            }
        }.buffer()

        val body = object : ResponseBody() {
            override fun contentType(): MediaType = "video/x-flv".toMediaType()
            override fun contentLength(): Long = -1L
            override fun source(): BufferedSource = source
        }

        return Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .header("Content-Type", "video/x-flv")
            .body(body)
            .build()
    }

    private fun buildStream(
        platform: Platform,
        url: String,
        backupUrl: String? = null,
        expiresAtEpochSec: Long? = null,
        headers: Map<String, String> = emptyMap()
    ): PlayableStream {
        val q = StreamQuality("0", "原画")
        val l1 = StreamLine("tx", "主线路")
        val l2 = StreamLine("al", "备线路")
        val candidates = ArrayList<StreamCandidateUrl>().apply {
            add(StreamCandidateUrl(l1, url, StreamFormat.FLV))
            if (backupUrl != null) {
                add(StreamCandidateUrl(l2, backupUrl, StreamFormat.FLV))
            }
        }
        return PlayableStream(
            platform = platform,
            roomId = "60066",
            realRoomId = "60066",
            qualities = listOf(q),
            lines = if (backupUrl != null) listOf(l1, l2) else listOf(l1),
            currentQuality = q,
            currentLine = l1,
            url = url,
            candidateUrls = candidates,
            headers = headers,
            format = StreamFormat.FLV,
            expiresAtEpochSec = expiresAtEpochSec
        )
    }

    @Test
    fun huyaBilibiliAndLoggedInDouyuDoNotProactivelySwitchAt285sWhileAnonymousDouyuSplicesAt285s() {
        val baseEpochSec = 1_800_000_000L
        val startMs = baseEpochSec * 1000L

        // 1. Trigger calculation verification for both Player DataSource (285s) & Recorder (282s)
        val huya24h = buildStream(
            platform = Platform.HUYA,
            url = "https://tx.flv.huya.com/src/60066.flv",
            expiresAtEpochSec = baseEpochSec + 86_400L
        )
        val bili24h = buildStream(
            platform = Platform.BILIBILI,
            url = "https://cn-gotcha04.bilivideo.com/live-bvc/6.flv",
            expiresAtEpochSec = baseEpochSec + 86_400L
        )
        val biliNoExpiry = buildStream(
            platform = Platform.BILIBILI,
            url = "https://cn-gotcha04.bilivideo.com/live-bvc/6.flv",
            expiresAtEpochSec = null
        )
        val loggedInDouyu = buildStream(
            platform = Platform.DOUYU,
            url = "https://tc-tct.douyucdn2.cn/dyliveflv1/9999r.flv",
            expiresAtEpochSec = null,
            headers = mapOf("Cookie" to "acf_uid=123; acf_auth=logged_in_secret")
        )
        val anonDouyu = buildStream(
            platform = Platform.DOUYU,
            url = "https://tc-tct.douyucdn2.cn/dyliveflv1/9999r.flv",
            expiresAtEpochSec = baseEpochSec + 3600L
        )

        assertEquals(
            startMs + 86_400_000L - SeamlessFlvRenewalDataSource.PROACTIVE_RENEW_LEAD_MS,
            SeamlessFlvRenewalDataSource.computeProactivePrefetchTriggerAtMs(huya24h, startMs)
        )
        assertEquals(
            startMs + 86_400_000L - SeamlessFlvRenewalDataSource.PROACTIVE_RENEW_LEAD_MS,
            SeamlessFlvRenewalDataSource.computeProactivePrefetchTriggerAtMs(bili24h, startMs)
        )
        assertNull(SeamlessFlvRenewalDataSource.computeProactivePrefetchTriggerAtMs(biliNoExpiry, startMs))
        assertNull(SeamlessFlvRenewalDataSource.computeProactivePrefetchTriggerAtMs(loggedInDouyu, startMs))
        assertEquals(
            startMs + SeamlessFlvRenewalDataSource.DOUYU_PROACTIVE_SWITCH_MS,
            SeamlessFlvRenewalDataSource.computeProactivePrefetchTriggerAtMs(anonDouyu, startMs)
        )

        // Exact same anonymous-Douyu-only 282s gating in LiveStreamRecorder
        assertEquals(
            startMs + 86_400_000L - LiveStreamRecorder.RECORDER_PROACTIVE_RENEW_LEAD_MS,
            LiveStreamRecorder.computeRecorderProactiveTriggerAtMs(huya24h, startMs)
        )
        assertNull(LiveStreamRecorder.computeRecorderProactiveTriggerAtMs(loggedInDouyu, startMs))
        assertEquals(
            startMs + LiveStreamRecorder.DOUYU_RECORDER_PROACTIVE_SWITCH_MS,
            LiveStreamRecorder.computeRecorderProactiveTriggerAtMs(anonDouyu, startMs)
        )

        // 2. End-to-end DataSource verification for Huya 24h stream across +285s and +3600s (1 hour): ZERO reconnects!
        run {
            val nowMs = AtomicLong(startMs)
            val huyaQueue = LinkedBlockingQueue<ByteArray>()
            val requestedUrls = Collections.synchronizedList(ArrayList<String>())
            val renewCount = AtomicInteger(0)

            val client = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    requestedUrls.add(chain.request().url.toString())
                    streamingResponse(chain.request(), huyaQueue)
                }
                .build()

            val ds = SeamlessFlvRenewalDataSource(
                callFactory = client,
                initialStream = huya24h,
                onRenewStream = {
                    renewCount.incrementAndGet()
                    huya24h.copy(url = "https://tx.flv.huya.com/src/60066_renewed.flv")
                },
                clockMs = { nowMs.get() }
            )

            try {
                ds.open(testDataSpec())
                val outBuf = ByteArray(4096)

                huyaQueue.offer(flvHeader() + makeAvcTag(0L, keyframe = true, seqHeader = true) + makeAvcTag(1000L, keyframe = true))
                assertTrue(ds.read(outBuf, 0, outBuf.size) > 0)

                // Advance past 285s (+286s) and past 1 hour (+3600s): Huya 24h stream must stay open with 0 renewals!
                nowMs.set(startMs + 286_000L)
                huyaQueue.offer(makeAvcTag(286_000L, keyframe = true))
                assertTrue(ds.read(outBuf, 0, outBuf.size) > 0)

                nowMs.set(startMs + 3_600_000L)
                huyaQueue.offer(makeAvcTag(3_600_000L, keyframe = true))
                assertTrue(ds.read(outBuf, 0, outBuf.size) > 0)

                assertEquals("Huya 24h stream must NOT trigger proactive renewal at 285s or 1h", 0, renewCount.get())
                assertEquals(1, requestedUrls.size)
            } finally {
                ds.close()
            }
        }

        // 3. End-to-end DataSource verification for Bilibili 24h stream across +285s: ZERO reconnects!
        run {
            val nowMs = AtomicLong(startMs)
            val biliQueue = LinkedBlockingQueue<ByteArray>()
            val renewCount = AtomicInteger(0)

            val client = OkHttpClient.Builder()
                .addInterceptor { chain -> streamingResponse(chain.request(), biliQueue) }
                .build()

            val ds = SeamlessFlvRenewalDataSource(
                callFactory = client,
                initialStream = bili24h,
                onRenewStream = {
                    renewCount.incrementAndGet()
                    bili24h
                },
                clockMs = { nowMs.get() }
            )

            try {
                ds.open(testDataSpec())
                val outBuf = ByteArray(4096)
                biliQueue.offer(flvHeader() + makeAvcTag(0L, keyframe = true, seqHeader = true))
                assertTrue(ds.read(outBuf, 0, outBuf.size) > 0)

                nowMs.set(startMs + 300_000L)
                biliQueue.offer(makeAvcTag(300_000L, keyframe = true))
                assertTrue(ds.read(outBuf, 0, outBuf.size) > 0)

                assertEquals("Bilibili 24h stream must NOT trigger proactive renewal at 285s", 0, renewCount.get())
            } finally {
                ds.close()
            }
        }

        // 4. End-to-end DataSource verification for Anonymous Douyu at +285s: DOES proactively prefetch & splice!
        run {
            val nowMs = AtomicLong(startMs)
            val seg0Queue = LinkedBlockingQueue<ByteArray>()
            val seg1Queue = LinkedBlockingQueue<ByteArray>()
            val renewCount = AtomicInteger(0)
            val recoveryFlag = AtomicBoolean(false)

            val anonDouyu0 = buildStream(
                platform = Platform.DOUYU,
                url = "https://tc-tct.douyucdn2.cn/dyliveflv1/seg0.flv",
                expiresAtEpochSec = baseEpochSec + 300L
            )
            val anonDouyu1 = anonDouyu0.copy(url = "https://tc-tct.douyucdn2.cn/dyliveflv1/seg1.flv")

            val client = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    if (chain.request().url.encodedPath.endsWith("seg0.flv")) {
                        streamingResponse(chain.request(), seg0Queue)
                    } else {
                        streamingResponse(chain.request(), seg1Queue)
                    }
                }
                .build()

            val ds = SeamlessFlvRenewalDataSource(
                callFactory = client,
                initialStream = anonDouyu0,
                onRenewStream = {
                    renewCount.incrementAndGet()
                    anonDouyu1
                },
                inPlaceRecoveryActive = recoveryFlag,
                clockMs = { nowMs.get() }
            )

            val combined = ByteArrayOutputStream()
            try {
                ds.open(testDataSpec())
                val buf = ByteArray(4096)

                // Segment 0 up to 285,000 ms
                seg0Queue.offer(
                    flvHeader() +
                        makeAvcTag(0L, keyframe = true, seqHeader = true) +
                        makeAvcTag(285_000L, keyframe = true)
                )
                val n0 = ds.read(buf, 0, buf.size)
                assertTrue(n0 > 0)
                combined.write(buf, 0, n0)
                assertEquals(0, renewCount.get())

                // Reach 285s -> read() starts proactive prefetch job in background
                nowMs.set(startMs + 285_000L)
                seg0Queue.offer(makeAvcTag(285_033L, keyframe = false))
                seg1Queue.offer(
                    flvHeader() +
                        makeAvcTag(0L, keyframe = true, seqHeader = true) +
                        makeAvcTag(0L, keyframe = true) // even if seg1 resets timestamps to 0 ms!
                )

                val n1 = ds.read(buf, 0, buf.size)
                assertTrue(n1 > 0)
                combined.write(buf, 0, n1)

                // Wait briefly for async prefetch coroutine to complete, then next read switches & splices seg1!
                val deadline = System.currentTimeMillis() + 2_000L
                while (renewCount.get() == 0 && System.currentTimeMillis() < deadline) {
                    Thread.sleep(10L)
                }
                assertEquals(1, renewCount.get())
                Thread.sleep(30L) // allow openStreamWithCandidateFailover on Dispatchers.IO to complete

                val n2 = ds.read(buf, 0, buf.size)
                assertTrue(n2 > 0)
                combined.write(buf, 0, n2)
                assertFalse("inPlaceRecoveryActive must clear once spliced keyframe drains", recoveryFlag.get())

                // Parse entire output stream: single valid FLV header and monotonic timestamps across 285s splice!
                val demux = FlvDemuxer()
                demux.push(combined.toByteArray())
                assertTrue(demux.skipHeader())
                val timestamps = ArrayList<Long>()
                while (true) {
                    val t = demux.nextTag() ?: break
                    timestamps.add(t.timestampMs)
                }
                assertEquals(listOf(0L, 285_000L, 285_033L, 285_066L), timestamps)
            } finally {
                ds.close()
            }
        }
    }

    @Test
    fun interruptingReaderThreadReturnsEndOfInputImmediatelyWithZeroFailoverRequestsToBackupCdn() {
        val logDir = tempFolder.newFolder("interrupt_http_log")
        val logger = RollingFileLogger(logDir = logDir, asyncDiskWrites = false)
        val blockedInReadLatch = CountDownLatch(1)
        val txHits = AtomicInteger(0)
        val alHits = AtomicInteger(0)
        val renewHits = AtomicInteger(0)

        try {
            val client = OkHttpClient.Builder()
                .addInterceptor(DiagnosticHttpInterceptor(logger = logger))
                .addInterceptor { chain ->
                    val req = chain.request()
                    if (req.url.host == "tx.flv.huya.com") {
                        txHits.incrementAndGet()
                        val blockingSource = object : Source {
                            private var sentInitial = false
                            override fun read(sink: Buffer, byteCount: Long): Long {
                                if (!sentInitial) {
                                    sentInitial = true
                                    val initial = flvHeader() + makeAvcTag(0L, keyframe = true, seqHeader = true)
                                    sink.write(initial)
                                    return initial.size.toLong()
                                }
                                blockedInReadLatch.countDown()
                                try {
                                    Thread.sleep(30_000L)
                                } catch (e: InterruptedException) {
                                    // Note: Thread.sleep CLEARS Thread.isInterrupted, reproducing the exact worst-case
                                    // where an underlying blocking read throws InterruptedIOException without flag set!
                                    throw InterruptedIOException("interrupted")
                                }
                                return -1L
                            }

                            override fun timeout(): Timeout = Timeout.NONE
                            override fun close() {}
                        }.buffer()

                        val body = object : ResponseBody() {
                            override fun contentType(): MediaType = "video/x-flv".toMediaType()
                            override fun contentLength(): Long = -1L
                            override fun source(): BufferedSource = blockingSource
                        }
                        Response.Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(body)
                            .build()
                    } else {
                        alHits.incrementAndGet()
                        fail("Backup CDN al.flv.huya.com MUST NEVER be contacted when Loader thread is interrupted!")
                        throw AssertionError()
                    }
                }
                .build()

            val stream = buildStream(
                platform = Platform.HUYA,
                url = "https://tx.flv.huya.com/src/60066.flv?wsSecret=11112222",
                backupUrl = "https://al.flv.huya.com/src/60066.flv?wsSecret=33334444",
                expiresAtEpochSec = 1_900_000_000L
            )
            val ds = SeamlessFlvRenewalDataSource(
                callFactory = client,
                initialStream = stream,
                onRenewStream = {
                    renewHits.incrementAndGet()
                    stream
                }
            )

            val readResult = AtomicInteger(999)
            val loaderThread = Thread({
                ds.open(testDataSpec())
                val buf = ByteArray(4096)
                val firstRead = ds.read(buf, 0, buf.size)
                assertTrue(firstRead > 0)
                // Second read blocks waiting for next live tag until ExoPlayer interrupts the Loader thread
                val secondRead = ds.read(buf, 0, buf.size)
                readResult.set(secondRead)
            }, "ExoPlayer:Loader:ProgressiveMediaPeriod")

            loaderThread.start()
            assertTrue("Loader thread should enter blocking read", blockedInReadLatch.await(3, TimeUnit.SECONDS))

            // ExoPlayer interrupts Loader thread BEFORE calling DataSource.close()!
            loaderThread.interrupt()
            loaderThread.join(3_000L)
            assertFalse("Loader thread must terminate promptly after interrupt", loaderThread.isAlive)

            assertEquals(C.RESULT_END_OF_INPUT, readResult.get())
            assertEquals(1, txHits.get())
            assertEquals("Zero failover requests to al.flv.huya.com", 0, alHits.get())
            assertEquals("Zero renewal callbacks on thread interrupt", 0, renewHits.get())

            // Also verify pre-interrupted thread calling read() immediately returns RESULT_END_OF_INPUT
            val preInterruptResult = AtomicInteger(999)
            val secondThread = Thread {
                Thread.currentThread().interrupt()
                preInterruptResult.set(ds.read(ByteArray(128), 0, 128))
            }
            secondThread.start()
            secondThread.join(2_000L)
            assertEquals(C.RESULT_END_OF_INPUT, preInterruptResult.get())
            assertEquals(0, alHits.get())

            ds.close()

            val errorLogs = logger.entries.value.filter { it.level == LogLevel.ERROR }
            assertTrue("Zero ERROR logs must be emitted on normal Loader cancellation, got: $errorLogs", errorLogs.isEmpty())
        } finally {
            logger.close()
        }
    }

    @Test
    fun diagnosticHttpInterceptorLogsInterruptedExceptionAsDebugCanceledButKeepsSocketTimeoutAsError() {
        val logDir = tempFolder.newFolder("diag_cancel_vs_timeout")
        val logger = RollingFileLogger(logDir = logDir, asyncDiskWrites = false)
        try {
            val client = OkHttpClient.Builder()
                .addInterceptor(DiagnosticHttpInterceptor(logger = logger))
                .addInterceptor { chain ->
                    when (chain.request().url.encodedPath) {
                        "/interrupted" -> {
                            // Simulates OkHttp ReentrantLock.lockInterruptibly() throwing InterruptedException
                            val sneaky: Throwable = InterruptedException()
                            @Suppress("UNCHECKED_CAST")
                            fun <T : Throwable> sneakyThrow(t: Throwable): Nothing = throw (t as T)
                            sneakyThrow<RuntimeException>(sneaky)
                        }
                        else -> throw SocketTimeoutException("Read timed out")
                    }
                }
                .build()

            try {
                client.newCall(Request.Builder().url("https://al.flv.huya.com/interrupted").build()).execute()
            } catch (_: Throwable) {
            }
            try {
                client.newCall(Request.Builder().url("https://al.flv.huya.com/timeout").build()).execute()
            } catch (_: Throwable) {
            }

            val entries = logger.entries.value
            assertEquals(2, entries.size)

            assertEquals(LogLevel.DEBUG, entries[0].level)
            assertTrue(entries[0].message.contains("<-- CANCELED GET https://al.flv.huya.com/interrupted"))

            assertEquals(LogLevel.ERROR, entries[1].level)
            assertTrue(entries[1].message.contains("<-- FAILED GET https://al.flv.huya.com/timeout"))
            assertTrue(entries[1].message.contains("SocketTimeoutException"))
        } finally {
            logger.close()
        }
    }

    @Test
    fun networkClientFactoryRoutesFlvStreamsToDedicatedHttp11ClientsAndKeepsHlsOnApiClients() {
        assertEquals(listOf(Protocol.HTTP_1_1), NetworkClientFactory.flvStreamClient.protocols)
        assertEquals(0, NetworkClientFactory.flvStreamClient.pingIntervalMillis)
        assertEquals(8_000, NetworkClientFactory.flvStreamClient.connectTimeoutMillis)
        assertEquals(8_000, NetworkClientFactory.flvStreamClient.readTimeoutMillis)

        assertEquals(listOf(Protocol.HTTP_1_1), NetworkClientFactory.legacyFlvStreamClient.protocols)
        assertEquals(0, NetworkClientFactory.legacyFlvStreamClient.pingIntervalMillis)
        assertEquals(8_000, NetworkClientFactory.legacyFlvStreamClient.connectTimeoutMillis)
        assertEquals(8_000, NetworkClientFactory.legacyFlvStreamClient.readTimeoutMillis)

        val huyaFlvReq = Request.Builder().url("https://tx.flv.huya.com/src/60066.flv?wsSecret=abc").build()
        val douyuLegacyFlvReq = Request.Builder().url("https://ws.edgesrv.com/live/9999r.flv?wsAuth=abc").build()
        val biliHlsReq = Request.Builder().url("https://d1--cn-gotcha04.bilivideo.com/live-bvc/6/index.m3u8").build()
        val biliM4sReq = Request.Builder().url("https://d1--cn-gotcha04.bilivideo.com/live-bvc/6/seg1.m4s").build()
        val legacyHlsReq = Request.Builder().url("https://ws.edgesrv.com/live/9999.m3u8").build()

        assertSame(NetworkClientFactory.flvStreamClient, NetworkClientFactory.selectStreamClient(huyaFlvReq))
        assertSame(NetworkClientFactory.legacyFlvStreamClient, NetworkClientFactory.selectStreamClient(douyuLegacyFlvReq))
        assertSame(NetworkClientFactory.apiClient, NetworkClientFactory.selectStreamClient(biliHlsReq))
        assertSame(NetworkClientFactory.apiClient, NetworkClientFactory.selectStreamClient(biliM4sReq))
        assertSame(NetworkClientFactory.legacyCdnStreamClient, NetworkClientFactory.selectStreamClient(legacyHlsReq))
    }
}
