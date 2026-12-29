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
import io.github.kasuganobot.stream.core.network.FlvRequestTrace
import io.github.kasuganobot.stream.core.network.IllegalTlsHostnameException
import io.github.kasuganobot.stream.core.network.NetworkClientFactory
import io.github.kasuganobot.stream.core.platform.FlvTapBootstrap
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
import org.junit.Assert.assertArrayEquals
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
import java.net.InetAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.util.Collections
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

@OptIn(UnstableApi::class)
class SeamlessFlvRenewalDataSourceTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun largeFlvFramesWithOffsetAndPartialReadsReachMedia3AndTheTapExactlyOnce() {
        val first = makeAvcTag(0, true, true)
        val key = makeFlvTag(9, 10, byteArrayOf(0x17, 1, 0, 0, 0) + ByteArray(400_000) { it.toByte() })
        val tail = makeAvcTag(40, false)
        val bytes = flvHeader() + first + key + tail
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body(bytes.toResponseBody("video/x-flv".toMediaType())).build()
        }.build()
        val tapped = ByteArrayOutputStream()
        val played = ByteArrayOutputStream()
        lateinit var splicer: FlvTagSplicer
        val ds = SeamlessFlvRenewalDataSource(
            callFactory = client,
            initialStream = buildStream(Platform.HUYA, "https://example.org/live.flv"),
            onSplicerReady = { _, active -> splicer = active },
            onFlvHeaderEmitted = { _, header -> tapped.write(header) },
            onFlvTagEmitted = FlvTagTapCallback { _, buffer, offset, length, _, _, _, _, _, _ ->
                tapped.write(buffer, offset, length)
            }
        )
        try {
            ds.open(testDataSpec())
            val dest = ByteArray(32_768 + 11)
            val sizes = intArrayOf(1, 6, 32_768, 513, 8_192)
            var read = 0
            while (played.size() < bytes.size) {
                dest.fill(0x77)
                val n = ds.read(dest, 5, sizes[read++ % sizes.size])
                assertTrue(n > 0)
                assertEquals(0x77, dest[4].toInt())
                assertEquals(0x77, dest[5 + n].toInt())
                played.write(dest, 5, n)
                if (read == 1 || read == 5) splicer.requestBufferTrim()
            }
            assertTrue(bytes.contentEquals(played.toByteArray()))
            assertTrue(bytes.contentEquals(tapped.toByteArray()))
            assertEquals(0, ds.splicedBuffer.count)
        } finally {
            ds.close()
        }
        assertTrue(ds.splicedBuffer.buf.isEmpty())
    }

    @Test
    fun directSplicingRetainsOnlyTheTailAndReusesKeyframeCapacityUntilTrimmed() {
        val output = SeamlessFlvRenewalDataSource.ZeroCopySplicedBuffer(128)
        val block = ByteArray(409_600) { it.toByte() }
        val destination = ByteArray(block.size + 5)
        val original = output.buf
        assertEquals(block.size + 1, output.writeThrough(destination, 2, block.size + 1) {
            output.write(10)
            output.write(block)
        })
        assertSame(original, output.buf)
        assertEquals(0, output.count)
        assertEquals(10, destination[2].toInt())
        assertTrue(block.contentEquals(destination.copyOfRange(3, 3 + block.size)))
        var prior: ByteArray? = null
        repeat(8) {
            assertEquals(1024, output.writeThrough(destination, 1, 1024) {
                output.write(block)
                output.write(5)
            })
            assertEquals(block.size - 1024 + 1, output.count)
            assertEquals(5, output.buf[output.count - 1].toInt())
            prior?.let { assertSame(it, output.buf) }
            prior = output.buf
            output.onDrained()
        }
        output.reset()
        assertEquals(128, output.buf.size)
        output.write(ByteArray(FlvConstants.REUSABLE_BUFFER_BYTES + 1))
        output.onDrained()
        assertEquals(128, output.buf.size)
        try {
            output.writeThrough(destination, 0, 1) {
                output.write(block)
                throw java.io.IOException("interrupted")
            }
            fail("Expected exception")
        } catch (_: java.io.IOException) {
            assertEquals(0, output.count)
        }
        assertEquals(1, output.writeThrough(destination, 3, 1) { output.write(12) })
        assertEquals(12, destination[3].toInt())
    }

    @Test
    fun exceptionallyLargeKeyframeReleasesStorageEvenWithAnotherPartialTag() {
        val demux = FlvDemuxer()
        val key = makeFlvTag(9, 10, byteArrayOf(0x17, 1, 0, 0, 0) + ByteArray(1_100_000))
        val next = makeAvcTag(30, false)
        demux.push(flvHeader() + key + next.copyOf(12))
        assertTrue(demux.skipHeader())
        assertTrue(key.contentEquals(demux.nextTag()!!.raw))
        assertEquals(12, demux.pendingBytes)
        demux.push(next, 12)
        var actualCapacity = 0
        demux.forEachNextTagSlice { tag ->
            actualCapacity = tag.buffer.size
            assertTrue(next.contentEquals(tag.toOwnedTag().raw))
        }
        assertEquals(64 * 1024, actualCapacity)
    }

    @Test
    fun trimmingNeverConsumesAPartialFlvTag() {
        val demux = FlvDemuxer()
        val key = makeFlvTag(9, 10, byteArrayOf(0x17, 1, 0, 0, 0) + ByteArray(300_000))
        val next = makeAvcTag(30, false)
        demux.push(flvHeader() + key.copyOf(120_000))
        assertTrue(demux.skipHeader())
        assertFalse(demux.trimIfPossible())
        demux.push(key.copyOfRange(120_000, key.size) + next.copyOf(12))
        assertTrue(key.contentEquals(demux.nextTag()!!.raw))
        assertTrue(demux.trimIfPossible())
        assertEquals(12, demux.pendingBytes)
        demux.push(next, 12)
        assertTrue(next.contentEquals(demux.nextTag()!!.raw))
    }

    @Test
    fun `restoring a video track reopens the same data source with a fresh FLV header and timeline`() {
        val spec = testDataSpec()
        val stream = buildStream(Platform.BILIBILI, "https://example.org/main.flv", "https://example.org/backup.flv")
        val first = flvHeader() + makeAvcTag(90_000, keyframe = true)
        val second = flvHeader() + makeAvcTag(5, keyframe = true)
        val requests = AtomicInteger()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val bytes = if (requests.getAndIncrement() == 0) first else second
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body(bytes.toResponseBody("video/x-flv".toMediaType())).build()
        }.build()
        val taps = mutableListOf<FlvTapBootstrap>()
        val headers = mutableListOf<ByteArray>()
        val source = SeamlessFlvRenewalDataSource(
            callFactory = client,
            initialStream = stream,
            onSplicerReady = { generation, splicer -> taps += splicer.snapshotBootstrap(generation) },
            onFlvHeaderEmitted = { _, header -> headers += header }
        )
        for (expected in listOf(first, second)) {
            try {
                source.open(spec)
                val buf = ByteArray(256)
                val read = source.read(buf, 0, buf.size)
                assertEquals(expected.size, read)
                assertTrue(expected.contentEquals(buf.copyOf(read)))
            } finally {
                source.close()
            }
        }
        assertEquals(2, requests.get())
        assertEquals(2, headers.size)
        assertTrue(headers.all { it.contentEquals(flvHeader()) })
        assertEquals(2, taps.size)
        assertTrue(taps.all { it.flvHeaderBytes == null })
    }

    @Test
    fun reopeningPrefersActivatedRequestWithItsOwnHeadersAndKeepsAllCompatibleFallbacks() {
        val a = "https://tx.example/live.flv"
        val b = "https://al.example/live.flv"
        val base = buildStream(Platform.HUYA, a, b, headers = mapOf("X-Shared" to "common"))
        val primary = base.candidateUrls.first().copy(headers = mapOf("X-Line" to "tx", "X-Private" to "tx"))
        val backup = base.candidateUrls.last().copy(headers = mapOf("X-Line" to "al"))
        val stream = base.copy(candidateUrls = listOf(
            primary,
            backup.copy(url = "https://wrong.example/other.flv", line = backup.line.copy(videoCodec = "hevc")),
            backup.copy(url = "https://wrong.example/manifest", format = StreamFormat.HLS),
            backup
        ))
        val attempts = mutableListOf<Request>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            attempts += request
            if (attempts.size == 1) throw IllegalTlsHostnameException("invalid_edge.example")
            // The resolved edge and the original request are not interchangeable.
            Response.Builder().protocol(Protocol.HTTP_1_1)
                .request(request.newBuilder().url("https://redirect.example/temporary.flv").build())
                .code(if (attempts.size == 4) 503 else 200).message("test")
                .body(flvHeader().toResponseBody()).build()
        }.build()
        val activated = mutableListOf<String>()
        val factory = SeamlessFlvRenewalDataSource.Factory(
            callFactory = client, initialStream = stream,
            onUpstreamActivated = { requested, _, _, _ -> activated += requested }
        )
        val source = factory.createDataSource()
        for ((index, dataSource) in listOf(source, source, factory.createDataSource()).withIndex()) {
            try {
                dataSource.open(testDataSpec(mapOf("X-Open" to index.toString())))
            } finally {
                dataSource.close()
            }
        }
        assertEquals(listOf(a, b, b, b, a), attempts.map { it.url.toString() })
        assertEquals(listOf("tx", "al", "al", "al", "tx"), attempts.map { it.header("X-Line") })
        assertEquals(listOf("0", "0", "1", "2", "2"), attempts.map { it.header("X-Open") })
        assertTrue(attempts.all { it.header("X-Shared") == "common" })
        assertTrue(attempts.filter { it.url.toString() == b }.all { it.header("X-Private") == null })
        assertEquals(listOf(b, b, a), activated)
        val traces = attempts.map { checkNotNull(it.tag(FlvRequestTrace::class.java)) }
        assertEquals(listOf(1, 2, 1, 1, 2), traces.map { it.attempt })
        assertEquals(3, traces.map { it.openId }.distinct().size)
        assertEquals(traces[0].openId, traces[1].openId)
        assertEquals(traces[3].openId, traces[4].openId)
    }

    @Test
    fun onlyRepeatedInvalidTlsRedirectsDemoteAHostAndManualSelectionAlwaysGetsAnAttempt() {
        var now = 1L
        val health = FlvRouteHealth { now }
        val a = "https://tx.example/live.flv"
        val b = "https://al.example/live.flv"
        val stream = buildStream(Platform.HUYA, a, b)
        val requests = mutableListOf<String>()
        var rejectA = true
        var failB = false
        var timeout = true
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            requests += request.url.host
            if (request.url.host == "tx.example" && rejectA) {
                if (timeout) throw SocketTimeoutException("test")
                throw IllegalTlsHostnameException("invalid_edge.example")
            }
            Response.Builder().protocol(Protocol.HTTP_1_1).request(request)
                .code(if (request.url.host == "al.example" && failB) 503 else 200)
                .message("test").body(flvHeader().toResponseBody()).build()
        }.build()
        fun attempt(vararg hosts: String, manual: Boolean = false, source: PlayableStream = stream) {
            requests.clear()
            val dataSource = SeamlessFlvRenewalDataSource(
                client, source, routes = FlvSourceRoutes(health, manual)
            )
            try {
                dataSource.open(testDataSpec())
            } finally {
                dataSource.close()
            }
            assertEquals(hosts.toList(), requests)
        }
        repeat(2) { attempt("tx.example", "al.example") }
        timeout = false
        repeat(2) { attempt("tx.example", "al.example") }
        attempt("al.example")
        attempt("tx.example", "al.example", source = stream.copy(platform = Platform.DOUYIN))
        attempt("tx.example", "al.example", manual = true)
        now += 120_000L
        repeat(2) { attempt("tx.example", "al.example") }
        attempt("al.example")
        val previous = health.network
        health.networkChanged()
        repeat(2) { health.rejected(previous, Platform.HUYA, "tx.example") }
        repeat(2) { attempt("tx.example", "al.example") }
        failB = true
        rejectA = false
        attempt("al.example", "tx.example")
        attempt("tx.example")
        repeat(2) { health.rejected(health.network, Platform.HUYA, "tx.example") }
        attempt("tx.example", source = buildStream(Platform.HUYA, a))
    }

    @Test
    fun explicitBackupDeadlinesHandleSecondsMillisecondsAndHexButIgnoreIssuanceTimes() {
        val url = "https://backup.example/live.flv?"
        val prior = 1_800_000_500L
        for (platform in listOf(Platform.DOUYIN, Platform.KUAISHOU)) {
            val stream = buildStream(platform, url, expiresAtEpochSec = prior)
            for (field in listOf("expire", "expires")) {
                assertEquals(1_800_000_000L, flvDeadline(stream, url + field + "=1800000000"))
                assertEquals(1_800_000_000L, flvDeadline(stream, url + field + "=1800000000000"))
                assertEquals(1_800_000_000L, flvDeadline(stream, url + field + "=" + 1_800_000_000L.toString(16)))
            }
            assertEquals(prior, flvDeadline(stream, url + "wsTime=1800000000"))
        }
    }

    @Test
    fun independentBackupExpiryAndSingleRefreshProtectFirstOpenEvenAcrossLoaderRetries() {
        val expired = "https://primary.example/live.flv?expires=1799999999"
        val valid = "https://backup.example/live.flv?expires=1800000100"
        val stream = buildStream(Platform.BILIBILI, expired, valid, expiresAtEpochSec = 1_799_999_999L)
        val stale = buildStream(Platform.BILIBILI, expired, expiresAtEpochSec = 1_799_999_999L)
        val attempts = mutableListOf<String>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            attempts += request.url.toString()
            Response.Builder().protocol(Protocol.HTTP_1_1).request(request)
                .code(200).message("test").body(flvHeader().toResponseBody()).build()
        }.build()
        var renewals = 0
        fun source(initial: PlayableStream, replacement: PlayableStream) = SeamlessFlvRenewalDataSource.Factory(
            callFactory = client, initialStream = initial, clockMs = { 1_800_000_000_000L },
            onRenewStream = { renewals++; replacement }
        )
        fun open(factory: SeamlessFlvRenewalDataSource.Factory) {
            val dataSource = factory.createDataSource()
            try {
                dataSource.open(testDataSpec())
            } finally {
                dataSource.close()
            }
        }
        open(source(stream, stale))
        assertEquals(0, renewals)
        assertEquals(listOf(valid), attempts)
        val renewed = source(stale, stream)
        repeat(2) { open(renewed) }
        assertEquals(1, renewals)
        assertEquals(listOf(valid, valid, valid), attempts)
        val stillExpired = source(stale, stale)
        repeat(2) {
            try {
                open(stillExpired)
                fail("No expired request may reach the CDN")
            } catch (_: java.io.IOException) {
                // A Media3 retry cannot spend the same source's renewal again.
            }
        }
        assertEquals(2, renewals)
        assertEquals(3, attempts.size)
    }

    @Test
    fun networkChangeClearsReopenPreferenceAndExpiredAddressesAreReplacedBeforeConnecting() {
        var now = 1_800_000_000_000L
        val health = FlvRouteHealth { now }
        val a = "https://tx.example/main.flv"
        val b = "https://al.example/backup.flv?expires=1800000030"
        val c = "https://hs.example/fresh.flv"
        val stream = buildStream(Platform.BILIBILI, a, b, expiresAtEpochSec = 1_800_000_100L)
        val attempts = mutableListOf<String>()
        var renewals = 0
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            attempts += request.url.toString()
            Response.Builder().protocol(Protocol.HTTP_1_1).request(request)
                .code(if (request.url.toString() == a && attempts.size <= 3) 503 else 200)
                .message("test").body(flvHeader().toResponseBody()).build()
        }.build()
        val source = SeamlessFlvRenewalDataSource(
            client, stream, clockMs = { now }, routes = FlvSourceRoutes(health),
            onRenewStream = { renewals++; buildStream(Platform.BILIBILI, c) }
        )
        fun open() {
            try {
                source.open(testDataSpec())
            } finally {
                source.close()
            }
        }
        open()
        health.networkChanged()
        open()
        now += 31_000
        open()
        now += 70_000
        open()
        open()
        assertEquals(listOf(a, b, a, b, a, c, c), attempts)
        assertEquals(1, renewals)
    }

    @Test
    fun `HTTP success and discarded FLV tags cannot keep an empty renewal loop alive`() {
        val stream = buildStream(Platform.BILIBILI, "https://example.org/main.flv")
        val requests = AtomicInteger()
        val renewals = AtomicInteger()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val bytes = when (requests.getAndIncrement()) {
                0 -> flvHeader() + makeAvcTag(100, keyframe = true)
                1 -> byteArrayOf()
                2 -> flvHeader()
                3 -> flvHeader() + makeAvcTag(110, keyframe = true, seqHeader = true)
                4 -> flvHeader() + makeFlvTag(FlvConstants.TAG_SCRIPT, 120, byteArrayOf(1, 2))
                else -> flvHeader() + makeAvcTag(130, keyframe = false)
            }
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body(bytes.toResponseBody("video/x-flv".toMediaType())).build()
        }.build()
        val source = SeamlessFlvRenewalDataSource(
            callFactory = client,
            initialStream = stream,
            onRenewStream = { stream.takeIf { renewals.incrementAndGet() <= 5 } }
        )
        try {
            source.open(testDataSpec())
            val buffer = ByteArray(4096)
            assertTrue(source.read(buffer, 0, buffer.size) > 0)
            while (source.read(buffer, 0, buffer.size) != C.RESULT_END_OF_INPUT) { /* drain */ }
            assertEquals(5, renewals.get())
            assertEquals(6, requests.get())
        } finally {
            source.close()
        }
    }

    @Test
    fun `speculative FLV retries slow down independently and reset after a switch`() {
        val backoff = FlvPrefetchBackoff()
        var now = 0L
        for (delay in listOf(2_000L, 4_000L, 8_000L, 16_000L, 30_000L, 30_000L)) {
            assertTrue(backoff.permits(now))
            backoff.failed(now)
            now += delay
            assertFalse(backoff.permits(now - 1))
        }
        backoff.reset()
        assertTrue(backoff.permits(0))
        backoff.failed(0)
        assertTrue(backoff.permits(2_000))
    }

    @Test
    fun `FLV failover and renewal never feed an incompatible codec into the current extractor`() {
        val stream = buildStream(Platform.BILIBILI, "https://example.org/source.flv", "https://example.org/backup.flv")
        val primary = stream.currentLine.copy(videoCodec = "hevc")
        val avc = stream.candidateUrls.last()
        val mixed = stream.copy(
            currentLine = primary,
            candidateUrls = listOf(stream.candidateUrls.first().copy(line = primary), avc.copy(line = avc.line.copy(videoCodec = "avc")))
        )
        assertEquals(listOf(stream.url), SeamlessFlvRenewalDataSource.buildFlvCandidates(mixed).map { it.url })
        assertEquals(listOf(avc.url), SeamlessFlvRenewalDataSource.buildFlvCandidates(mixed, videoCodec = "avc").map { it.url })
    }

    @Test
    fun `replacing a media source aborts pending FLV headers and blocked body reads without renewing`() {
        for (afterHeaders in listOf(false, true)) {
            val pool = Executors.newSingleThreadExecutor()
            try {
                ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
                    server.soTimeout = 5_000
                    val url = "http://127.0.0.1:${server.localPort}/live.flv"
                    val renewals = AtomicInteger()
                    val client = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).build()
                    val factory = SeamlessFlvRenewalDataSource.Factory(
                        callFactory = client,
                        initialStream = buildStream(Platform.BILIBILI, url, "$url?backup"),
                        onRenewStream = { renewals.incrementAndGet(); null }
                    )
                    val reading = CountDownLatch(1)
                    val worker = pool.submit<Boolean> {
                        val source = factory.createDataSource()
                        try {
                            source.open(testDataSpec())
                            reading.countDown()
                            source.read(ByteArray(512), 0, 512) == C.RESULT_END_OF_INPUT
                        } catch (_: InterruptedIOException) {
                            true
                        } finally {
                            source.close()
                        }
                    }
                    server.accept().use { socket ->
                        socket.soTimeout = 3_000
                        val input = socket.getInputStream().bufferedReader()
                        while (!input.readLine().isNullOrEmpty()) { /* consume headers */ }
                        if (afterHeaders) {
                            socket.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 4096\r\n\r\n".toByteArray())
                            assertTrue(reading.await(3, TimeUnit.SECONDS))
                        }
                        assertFalse(worker.isDone)
                        factory.cancel()
                        assertTrue(worker.get(2, TimeUnit.SECONDS))
                        assertEquals(-1, input.read())
                        assertEquals(0, renewals.get())
                    }
                }
            } finally {
                pool.shutdownNow()
            }
        }
    }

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
                    chunks.poll(5, TimeUnit.SECONDS)
                        ?: throw AssertionError("Timed out waiting for a simulated FLV chunk")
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
            val allowPrefetch = CompletableDeferred<Unit>()
            val prefetchComplete = CountDownLatch(1)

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
                    currentCoroutineContext().job.invokeOnCompletion { prefetchComplete.countDown() }
                    renewCount.incrementAndGet()
                    allowPrefetch.await()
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

                // Force the last old-stream tag to arrive before prefetch completes, then
                // wait for the actual Deferred to finish opening seg1, even on a busy machine.
                allowPrefetch.complete(Unit)
                assertTrue("Expected proactive prefetch", prefetchComplete.await(5, TimeUnit.SECONDS))
                assertEquals(1, renewCount.get())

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

            assertEquals(LogLevel.WARN, entries[1].level)
            assertTrue(entries[1].message.contains("<-- FAILED GET https://al.flv.huya.com/timeout"))
            assertTrue(entries[1].message.contains("SocketTimeoutException"))
            assertFalse("Transient SocketTimeoutException must emit 1-line WARN without stacktrace", entries[1].message.contains("\n"))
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

    @Test
    fun interruptingLoaderDuringRunBlockingRenewalPreservesInterruptBitAndDoesNotLoopMaxRenewFailures() {
        val seg0Queue = LinkedBlockingQueue<ByteArray>()
        val enteredRenewerLatch = CountDownLatch(1)
        val renewAttempts = AtomicInteger(0)

        val client = OkHttpClient.Builder()
            .addInterceptor { chain -> streamingResponse(chain.request(), seg0Queue) }
            .build()

        // Use >45s elapsed clock so early-candidate failover is skipped and recoverOrRenewUpstream enters runBlocking { renewer() }
        val nowMs = AtomicLong(1_000_000L)
        val stream = buildStream(
            platform = Platform.DOUYU,
            url = "https://tc-tct.douyucdn2.cn/dyliveflv1/seg0.flv"
        )

        val ds = SeamlessFlvRenewalDataSource(
            callFactory = client,
            initialStream = stream,
            onRenewStream = {
                renewAttempts.incrementAndGet()
                enteredRenewerLatch.countDown()
                kotlinx.coroutines.delay(30_000L)
                stream
            },
            clockMs = { nowMs.get() }
        )

        val readReturn = AtomicInteger(999)
        val interruptBitPreserved = AtomicBoolean(false)

        val loaderThread = Thread({
            ds.open(testDataSpec())
            val buf = ByteArray(4096)
            seg0Queue.offer(flvHeader() + makeAvcTag(0L, keyframe = true, seqHeader = true))
            assertTrue(ds.read(buf, 0, buf.size) > 0)

            // Advance past EARLY_FAILURE_THRESHOLD_MS and signal EOF on seg0 while closed == false
            nowMs.addAndGet(60_000L)
            seg0Queue.offer(ByteArray(0))

            val res = ds.read(buf, 0, buf.size)
            readReturn.set(res)
            interruptBitPreserved.set(Thread.currentThread().isInterrupted)
        }, "ExoPlayer:Loader:RunBlockingInterruptTest")

        try {
            loaderThread.start()
            assertTrue("Loader thread should enter onRenewStream inside runBlocking", enteredRenewerLatch.await(3, TimeUnit.SECONDS))

            // Interrupt Loader thread BEFORE DataSource.close() (closed is still false!)
            loaderThread.interrupt()
            loaderThread.join(3_000L)
            assertFalse("Loader thread must abort renewal immediately without 5x retry sleep", loaderThread.isAlive)

            assertEquals(C.RESULT_END_OF_INPUT, readReturn.get())
            assertEquals("Must attempt renewer only once and NOT loop MAX_RENEW_FAILURES", 1, renewAttempts.get())
            assertTrue("Thread.isInterrupted bit MUST be restored after runBlocking clears it", interruptBitPreserved.get())
        } finally {
            ds.close()
        }
    }

    @Test
    fun interruptingLoaderDuringPendingPrefetchAwaitPreservesInterruptBitCancelsPrefetchAndSkipsFailover() {
        val seg0Queue = LinkedBlockingQueue<ByteArray>()
        val enteredPrefetchLatch = CountDownLatch(1)
        val prefetchCancelled = AtomicBoolean(false)
        val backupHits = AtomicInteger(0)
        val renewAttempts = AtomicInteger(0)
        val startMs = 1_800_000_000_000L
        val nowMs = AtomicLong(startMs)

        val stream = buildStream(
            platform = Platform.DOUYU,
            url = "https://tc-tct.douyucdn2.cn/dyliveflv1/seg0.flv",
            backupUrl = "https://al-tct.douyucdn2.cn/dyliveflv1/backup.flv",
            expiresAtEpochSec = 1_800_000_300L
        )

        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                if (chain.request().url.host.startsWith("al-")) {
                    backupHits.incrementAndGet()
                }
                streamingResponse(chain.request(), seg0Queue)
            }
            .build()

        val ds = SeamlessFlvRenewalDataSource(
            callFactory = client,
            initialStream = stream,
            onRenewStream = {
                renewAttempts.incrementAndGet()
                enteredPrefetchLatch.countDown()
                try {
                    kotlinx.coroutines.delay(30_000L)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    prefetchCancelled.set(true)
                    throw e
                }
                stream
            },
            clockMs = { nowMs.get() }
        )

        val readReturn = AtomicInteger(999)
        val interruptPreserved = AtomicBoolean(false)
        val loaderThread = Thread({
            ds.open(testDataSpec())
            val buf = ByteArray(4096)
            seg0Queue.offer(flvHeader() + makeAvcTag(0L, keyframe = true, seqHeader = true))
            assertTrue(ds.read(buf, 0, buf.size) > 0)

            // Trigger proactive prefetch at +285s, then hit EOF on seg0 so recoverOrRenewUpstream awaits pendingJob
            nowMs.set(startMs + 285_000L)
            seg0Queue.offer(makeAvcTag(285_000L, keyframe = true))
            assertTrue(ds.read(buf, 0, buf.size) > 0)

            try {
                enteredPrefetchLatch.await(2, TimeUnit.SECONDS)
            } catch (_: InterruptedException) {
            }
            seg0Queue.offer(ByteArray(0))
            readReturn.set(ds.read(buf, 0, buf.size))
            interruptPreserved.set(Thread.currentThread().isInterrupted)
        }, "ExoPlayer:Loader:PrefetchInterruptTest")

        try {
            loaderThread.start()
            assertTrue("Background prefetch should start at +285s", enteredPrefetchLatch.await(3, TimeUnit.SECONDS))
            Thread.sleep(40L) // ensure loaderThread is parked inside runBlocking { pendingJob.await() }

            loaderThread.interrupt()
            loaderThread.join(3_000L)
            assertFalse(loaderThread.isAlive)
            assertEquals(C.RESULT_END_OF_INPUT, readReturn.get())
            assertTrue("Interrupt flag must be preserved", interruptPreserved.get())
            assertEquals("Must not fall through to retry loop after prefetch await interrupt", 1, renewAttempts.get())
            assertEquals(0, backupHits.get())

            val cancelDeadline = System.currentTimeMillis() + 1_000L
            while (!prefetchCancelled.get() && System.currentTimeMillis() < cancelDeadline) {
                Thread.sleep(10L)
            }
            assertTrue("Pending prefetch coroutine must be cancelled promptly", prefetchCancelled.get())
        } finally {
            ds.close()
        }
    }

    @Test
    fun isCancelledCallbackAbortsReadAndFailoverImmediatelyWithoutThreadInterruptOrClose() {
        val seg0Queue = LinkedBlockingQueue<ByteArray>()
        val cancelled = AtomicBoolean(false)
        val backupHits = AtomicInteger(0)
        val renewHits = AtomicInteger(0)

        val stream = buildStream(
            platform = Platform.HUYA,
            url = "https://tx.flv.huya.com/src/60066.flv",
            backupUrl = "https://al.flv.huya.com/src/60066.flv"
        )

        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                if (chain.request().url.host == "al.flv.huya.com") {
                    backupHits.incrementAndGet()
                }
                streamingResponse(chain.request(), seg0Queue)
            }
            .build()

        val factory = SeamlessFlvRenewalDataSource.Factory(
            callFactory = client,
            initialStream = stream,
            onRenewStream = {
                renewHits.incrementAndGet()
                stream
            },
            isCancelled = { cancelled.get() }
        )
        val ds = factory.createDataSource()

        try {
            ds.open(testDataSpec())
            val buf = ByteArray(4096)
            seg0Queue.offer(flvHeader() + makeAvcTag(0L, keyframe = true, seqHeader = true))
            assertTrue(ds.read(buf, 0, buf.size) > 0)

            // Mark generation cancelled externally (e.g. controller switched room) right before upstream EOF
            cancelled.set(true)
            seg0Queue.offer(ByteArray(0))

            assertEquals(C.RESULT_END_OF_INPUT, ds.read(buf, 0, buf.size))
            assertEquals("Zero backup CDN failover calls when isCancelled() == true", 0, backupHits.get())
            assertEquals("Zero renewer calls when isCancelled() == true", 0, renewHits.get())
        } finally {
            ds.close()
        }
    }

    @Test
    fun buildFlvCandidatesStrictlyFiltersOutHlsFormatAndM3u8Paths() {
        val q = StreamQuality("10000", "原画")
        val l1 = StreamLine("tx", "线路 1")
        val l2 = StreamLine("al", "线路 2")
        val l3 = StreamLine("bd", "线路 3")
        val l4 = StreamLine("hw", "线路 4")

        val stream = PlayableStream(
            platform = Platform.BILIBILI,
            roomId = "6",
            realRoomId = "6",
            qualities = listOf(q),
            lines = listOf(l1, l2, l3, l4),
            currentQuality = q,
            currentLine = l1,
            url = "https://d1.bilivideo.com/live-bvc/primary.flv?token=1",
            candidateUrls = listOf(
                // HLS candidate WITHOUT ".m3u8" substring -> previously leaked due to `|| !contains(".m3u8")`!
                StreamCandidateUrl(l2, "https://d2.bilivideo.com/live-bvc/hls_manifest_endpoint?token=2", StreamFormat.HLS),
                // Mislabelled FLV format WITH ".m3u8" path -> previously leaked due to `format == FLV || ...`!
                StreamCandidateUrl(l3, "https://d3.bilivideo.com/live-bvc/index.m3u8?wsSecret=3", StreamFormat.FLV),
                // Valid FLV candidate whose query param happens to mention .m3u8 -> must be KEPT!
                StreamCandidateUrl(l4, "https://d4.bilivideo.com/live-bvc/backup.flv?ref=index.m3u8", StreamFormat.FLV)
            )
        )

        val candidates = SeamlessFlvRenewalDataSource.buildFlvCandidates(stream)
        assertEquals(
            listOf(
                "https://d1.bilivideo.com/live-bvc/primary.flv?token=1",
                "https://d4.bilivideo.com/live-bvc/backup.flv?ref=index.m3u8"
            ),
            candidates.map { it.url }
        )
    }

    @Test
    fun zeroCopySplicedBufferReusesBackingByteArrayAndNegativeClockSkewDoesNotBreakFailover() {
        val primaryQueue = LinkedBlockingQueue<ByteArray>()
        val backupQueue = LinkedBlockingQueue<ByteArray>()
        val nowMs = AtomicLong(500_000L)

        val stream = buildStream(
            platform = Platform.DOUYU,
            url = "https://tc-tct.douyucdn2.cn/dyliveflv1/primary.flv",
            backupUrl = "https://al-tct.douyucdn2.cn/dyliveflv1/backup.flv"
        )

        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                if (chain.request().url.encodedPath.endsWith("primary.flv")) {
                    streamingResponse(chain.request(), primaryQueue)
                } else {
                    streamingResponse(chain.request(), backupQueue)
                }
            }
            .build()

        val ds = SeamlessFlvRenewalDataSource(
            callFactory = client,
            initialStream = stream,
            clockMs = { nowMs.get() }
        )

        try {
            ds.open(testDataSpec())
            val initialBackingArray = ds.splicedBuffer.buf
            val readTarget = ByteArray(8192)

            primaryQueue.offer(flvHeader() + makeAvcTag(0L, keyframe = true, seqHeader = true) + makeAvcTag(100L, keyframe = true))
            assertTrue(ds.read(readTarget, 0, readTarget.size) > 0)
            assertSame("ZeroCopySplicedBuffer must reuse internal ByteArray without per-read allocation", initialBackingArray, ds.splicedBuffer.buf)

            primaryQueue.offer(makeAvcTag(200L, keyframe = false) + makeAvcTag(300L, keyframe = false))
            assertTrue(ds.read(readTarget, 0, readTarget.size) > 0)
            assertSame("ZeroCopySplicedBuffer must still retain identical backing ByteArray", initialBackingArray, ds.splicedBuffer.buf)

            // Simulate backward wall-clock jump (-120s negative skew) followed by early upstream disconnect:
            // clamped elapsedMs = 0 (< 45_000ms) must cleanly fail over to backup.flv!
            nowMs.set(380_000L)
            primaryQueue.offer(ByteArray(0))
            backupQueue.offer(flvHeader() + makeAvcTag(0L, keyframe = true, seqHeader = true) + makeAvcTag(1000L, keyframe = true))

            assertTrue("Must seamlessly fail over to backup candidate despite backward clock skew", ds.read(readTarget, 0, readTarget.size) > 0)
            assertSame(initialBackingArray, ds.splicedBuffer.buf)
        } finally {
            ds.close()
        }
    }

    @Test
    fun liveStreamRecorderClosesRacedFailoverResponseWhenStopRequestedConcurrently() {
        val backupOpenedLatch = CountDownLatch(1)
        val allowBackupReturnLatch = CountDownLatch(1)
        val backupClosed = AtomicBoolean(false)

        val stream = buildStream(
            platform = Platform.HUYA,
            url = "https://tx.flv.huya.com/src/primary.flv",
            backupUrl = "https://al.flv.huya.com/src/backup.flv"
        )

        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                if (req.url.host == "tx.flv.huya.com") {
                    // Primary sends header + 1 tag and immediately hits EOF to trigger failover
                    val payload = flvHeader() + makeAvcTag(0L, keyframe = true, seqHeader = true)
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(payload.toResponseBody("video/x-flv".toMediaType()))
                        .build()
                } else {
                    val trackedSource = object : Source {
                        override fun read(sink: Buffer, byteCount: Long): Long = -1L
                        override fun timeout(): Timeout = Timeout.NONE
                        override fun close() {
                            backupClosed.set(true)
                        }
                    }.buffer()
                    val trackedBody = object : ResponseBody() {
                        override fun contentType(): MediaType = "video/x-flv".toMediaType()
                        override fun contentLength(): Long = -1L
                        override fun source(): BufferedSource = trackedSource
                    }
                    val resp = Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(trackedBody)
                        .build()
                    backupOpenedLatch.countDown()
                    allowBackupReturnLatch.await(2, TimeUnit.SECONDS)
                    resp
                }
            }
            .build()

        val recorder = LiveStreamRecorder(
            callFactory = client,
            sinkFactory = { fileName, _ ->
                val file = java.io.File(tempFolder.root, fileName)
                val fos = java.io.FileOutputStream(file)
                object : io.github.kasuganobot.stream.recorder.RecordingOutputSink {
                    override val fileName: String = fileName
                    override val uriString: String = file.toURI().toString()
                    override val filePath: String = file.absolutePath
                    override val outputStream: java.io.OutputStream = fos
                    override fun finalizeSink(sizeBytes: Long, durationSec: Long) {
                        try {
                            fos.close()
                        } catch (_: Throwable) {
                        }
                    }
                    override fun discardSink() {
                        try {
                            fos.close()
                        } catch (_: Throwable) {
                        }
                        file.delete()
                    }
                }
            }
        )

        val room = io.github.kasuganobot.stream.core.model.LiveRoom(
            platform = Platform.HUYA,
            roomId = "60066",
            title = "Stop Race Test",
            streamerName = "Tester"
        )

        try {
            recorder.startRecording(room = room, stream = stream)
            assertTrue("Failover request should start after primary EOF", backupOpenedLatch.await(3, TimeUnit.SECONDS))

            // Trigger stopRecording on a separate thread so stopRequested becomes true BEFORE failover response returns!
            val stopper = Thread {
                recorder.stopRecording()
            }
            stopper.start()
            Thread.sleep(30L)
            allowBackupReturnLatch.countDown()
            stopper.join(3_000L)

            assertTrue("Raced failover ResponseBody MUST be closed without leaking socket", backupClosed.get())
        } finally {
            allowBackupReturnLatch.countDown()
            recorder.release()
        }
    }

    @Test
    fun dataSourceAndRecorderPatchHuyaFlags0x01AndFlushShortSingleFrameEofClipsCleanly() {
        val flags01Header = ByteBuffer.allocate(13).apply {
            put('F'.code.toByte())
            put('L'.code.toByte())
            put('V'.code.toByte())
            put(1)
            put(1) // flags = 0x01 (video only declared)
            putInt(9)
            putInt(0)
        }.array()

        // 1. Short 1-frame flags=0x01 clip hitting immediate EOF in SeamlessFlvRenewalDataSource:
        //    must flush buffered probe tags before returning RESULT_END_OF_INPUT and report exact network/demux bytes!
        val tinyEofClip = flags01Header +
            makeAvcTag(0L, keyframe = true, seqHeader = true) +
            makeAvcTag(33L, keyframe = true)
        val netBytesCounter = AtomicLong(0L)
        val flvCounters = FlvTelemetryCounters()
        val eofClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(tinyEofClip.toResponseBody("video/x-flv".toMediaType()))
                    .build()
            }
            .build()

        val ds = SeamlessFlvRenewalDataSource(
            callFactory = eofClient,
            initialStream = buildStream(Platform.HUYA, "https://tx.flv.huya.com/src/tiny.flv"),
            onNetworkBytesRead = { netBytesCounter.addAndGet(it.toLong()) },
            flvTelemetryCounters = flvCounters
        )
        val drainedOut = ByteArrayOutputStream()
        try {
            ds.open(testDataSpec())
            val smallBuf = ByteArray(16) // deliberately tiny buffer to test multi-read draining after EOF flush!
            while (true) {
                val n = ds.read(smallBuf, 0, smallBuf.size)
                if (n == C.RESULT_END_OF_INPUT) break
                assertTrue(n > 0)
                drainedOut.write(smallBuf, 0, n)
            }
        } finally {
            ds.close()
        }

        val drainedBytes = drainedOut.toByteArray()
        assertEquals(tinyEofClip.size, drainedBytes.size)
        assertEquals(0x01, drainedBytes[4].toInt() and 0xFF)
        assertEquals(tinyEofClip.size.toLong(), netBytesCounter.get())
        assertEquals(1L, flvCounters.demuxedVideoFrames.get())

        // 2. LiveStreamRecorder recording a Huya TX flags=0x01 stream WITH AAC audio patches saved .flv to flags=0x05!
        val huyaAvClip = flags01Header +
            makeAvcTag(0L, keyframe = true, seqHeader = true) +
            makeFlvTag(FlvConstants.TAG_AUDIO, 0L, byteArrayOf(0xAF.toByte(), 0x00, 0x12, 0x10)) +
            makeAvcTag(0L, keyframe = true) +
            makeFlvTag(FlvConstants.TAG_AUDIO, 21L, byteArrayOf(0xAF.toByte(), 0x01, 0x55))
        var recordedFile: java.io.File? = null
        val recClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(huyaAvClip.toResponseBody("video/x-flv".toMediaType()))
                    .build()
            }
            .build()
        val recorder = LiveStreamRecorder(
            callFactory = recClient,
            sinkFactory = { fileName, _ ->
                val f = java.io.File(tempFolder.root, fileName)
                recordedFile = f
                val fos = java.io.FileOutputStream(f)
                object : io.github.kasuganobot.stream.recorder.RecordingOutputSink {
                    override val fileName: String = fileName
                    override val uriString: String = f.toURI().toString()
                    override val filePath: String = f.absolutePath
                    override val outputStream: java.io.OutputStream = fos
                    override fun finalizeSink(sizeBytes: Long, durationSec: Long) {
                        try {
                            fos.close()
                        } catch (_: Throwable) {
                        }
                    }
                    override fun discardSink() {
                        try {
                            fos.close()
                        } catch (_: Throwable) {
                        }
                        f.delete()
                    }
                }
            }
        )
        try {
            recorder.startRecording(
                room = io.github.kasuganobot.stream.core.model.LiveRoom(
                    platform = Platform.HUYA,
                    roomId = "60066",
                    title = "Huya TX Audio Fix",
                    streamerName = "Tester"
                ),
                stream = buildStream(Platform.HUYA, "https://tx.flv.huya.com/src/60066.flv")
            )
            val deadline = System.currentTimeMillis() + 3_000L
            while (recorder.isRecording && System.currentTimeMillis() < deadline) {
                Thread.sleep(20L)
            }
            val saved = recorder.stopRecording()
            assertTrue(saved != null && saved.sizeBytes > 0L)
            val savedBytes = recordedFile!!.readBytes()
            assertEquals("Recorded Huya .flv header byte 4 MUST be patched to 0x05", 0x05, savedBytes[4].toInt() and 0xFF)
        } finally {
            recorder.release()
        }
    }

    @Test
    fun `steady-state FLV reads never invoke shouldSuppressRecovery or onInPlaceRecoveryStarted until real recovery`() {
        val stream = buildStream(
            Platform.HUYA,
            "https://tx.flv.huya.com/src/60066.flv",
            "https://al.flv.huya.com/src/60066.flv"
        )
        val firstPayload = flvHeader() +
            makeAvcTag(0L, keyframe = true, seqHeader = true) +
            makeAvcTag(0L, keyframe = true) +
            makeAvcTag(33L, keyframe = false)
        val recoveredKey = makeAvcTag(9_554L, keyframe = true)
        val recoveryPayload = flvHeader() + makeAvcTag(0L, keyframe = true, seqHeader = true) + recoveredKey
        val tapped = ByteArrayOutputStream()

        val requestCount = AtomicInteger(0)
        val suppressChecks = AtomicInteger(0)
        val recoveryStarts = AtomicInteger(0)
        val nowMs = AtomicLong(1_000L)

        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val idx = requestCount.getAndIncrement()
                val bodyBytes = if (idx == 0) firstPayload else recoveryPayload
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(bodyBytes.toResponseBody("video/x-flv".toMediaType()))
                    .build()
            }
            .build()

        val ds = SeamlessFlvRenewalDataSource(
            callFactory = client,
            initialStream = stream,
            onRenewStream = { stream },
            clockMs = { nowMs.get() },
            shouldSuppressRecovery = {
                suppressChecks.incrementAndGet()
                false
            },
            onInPlaceRecoveryStarted = {
                recoveryStarts.incrementAndGet()
            },
            onFlvTagEmitted = FlvTagTapCallback { _, bytes, offset, length, _, dts, pts, _, _, segment ->
                if (segment == 1) {
                    assertEquals(9_554L, dts)
                    assertEquals(9_554L, pts)
                    tapped.write(bytes, offset, length)
                }
            }
        )

        try {
            ds.open(testDataSpec())
            val buf = ByteArray(256)
            // First read drains steady-state segment 0 without reaching EOF or renewal threshold
            val n1 = ds.read(buf, 0, firstPayload.size)
            assertTrue(n1 > 0)
            assertEquals(
                "Steady-state read must NOT invoke shouldSuppressRecovery",
                0,
                suppressChecks.get()
            )
            assertEquals(
                "Steady-state read must NOT invoke onInPlaceRecoveryStarted",
                0,
                recoveryStarts.get()
            )

            // Next read hits segment-0 EOF -> triggers real upstream failover/recovery!
            val n2 = ds.read(buf, 0, buf.size)
            assertTrue(n2 > 0)
            // A 9,521 ms outage is closed for Media3 while the recording tap keeps the source key.
            assertArrayEquals(makeAvcTag(66L, keyframe = true), buf.copyOf(n2))
            assertArrayEquals(recoveredKey, tapped.toByteArray())
            assertTrue(
                "Upstream recovery must check shouldSuppressRecovery",
                suppressChecks.get() >= 1
            )
            assertEquals(
                "Upstream recovery must notify onInPlaceRecoveryStarted once",
                1,
                recoveryStarts.get()
            )
        } finally {
            ds.close()
        }
    }
}
