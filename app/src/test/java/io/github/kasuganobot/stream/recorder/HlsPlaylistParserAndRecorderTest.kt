package io.github.kasuganobot.stream.recorder

import io.github.kasuganobot.stream.core.media.HlsPlaylistParser
import io.github.kasuganobot.stream.core.model.LiveRoom
import io.github.kasuganobot.stream.core.model.LiveStatus
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.model.PlayableStream
import io.github.kasuganobot.stream.core.model.RecordingState
import io.github.kasuganobot.stream.core.model.StreamFormat
import io.github.kasuganobot.stream.core.model.StreamLine
import io.github.kasuganobot.stream.core.model.StreamQuality
import io.github.kasuganobot.stream.core.network.NetworkClientFactory
import io.github.kasuganobot.stream.player.FlvConstants
import io.github.kasuganobot.stream.player.FlvDemuxer
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.buffer
import okio.source
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class HlsPlaylistParserAndRecorderTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun parsesMasterPlaylistAndSelectsHighestBandwidthVariantWithResolvedUrl() {
        val masterText = """
            #EXTM3U
            #EXT-X-VERSION:6
            #EXT-X-STREAM-INF:BANDWIDTH=1800000,RESOLUTION=1280x720,CODECS="avc1.4d401f,mp4a.40.2"
            720p/chunklist.m3u8?token=abc
            #EXT-X-STREAM-INF:BANDWIDTH=6500000,RESOLUTION=1920x1080,CODECS="hev1.1.6.L120.90,mp4a.40.2"
            ../1080p60/index.m3u8?token=xyz&wsTime=999
        """.trimIndent()

        val parsed = HlsPlaylistParser.parse(
            playlistText = masterText,
            baseUrl = "https://d1--cn-gotcha04.bilivideo.com/live-bvc/12345/live_999/master.m3u8?trid=1"
        )
        assertTrue(parsed is HlsPlaylistParser.HlsParsedPlaylist.Master)
        val master = parsed as HlsPlaylistParser.HlsParsedPlaylist.Master
        assertEquals(2, master.variants.size)
        val best = master.bestVariant()
        assertNotNull(best)
        assertEquals(6_500_000L, best!!.bandwidth)
        assertEquals("hev1.1.6.L120.90,mp4a.40.2", best.codecs)
        assertEquals(
            "https://d1--cn-gotcha04.bilivideo.com/live-bvc/12345/1080p60/index.m3u8?token=xyz&wsTime=999",
            best.url
        )
    }

    @Test
    fun parsesFmp4MediaPlaylistWithExtXMapByteRangesAndSequenceNumbers() {
        val mediaText = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:5020
            #EXT-X-MAP:URI="init_h264.mp4",BYTERANGE="720@0"
            #EXTINF:2.000,
            #EXT-X-BYTERANGE:102400@720
            seg_5020.m4s?sign=1
            #EXTINF:1.984,
            #EXT-X-BYTERANGE:98304
            seg_5020.m4s?sign=1
            #EXTINF:2.000,
            #EXT-X-BYTERANGE:4096
            /abs/seg_5021.m4s?sign=2
        """.trimIndent()

        val parsed = HlsPlaylistParser.parse(
            playlistText = mediaText,
            baseUrl = "https://cdn.example.com/live/room88/playlist.m3u8?auth=ok"
        )
        assertTrue(parsed is HlsPlaylistParser.HlsParsedPlaylist.Media)
        val media = parsed as HlsPlaylistParser.HlsParsedPlaylist.Media
        assertTrue(media.hasInitMap)
        assertFalse(media.isEndList)
        assertEquals(5020L, media.mediaSequence)
        assertEquals(3, media.segments.size)

        val first = media.segments[0]
        assertEquals(5020L, first.sequenceNumber)
        assertEquals("https://cdn.example.com/live/room88/seg_5020.m4s?sign=1", first.url)
        assertEquals("https://cdn.example.com/live/room88/init_h264.mp4", first.initMap?.url)
        assertEquals("bytes=0-719", first.initMap?.byteRange?.httpRangeHeader)
        assertEquals("bytes=720-103119", first.byteRange?.httpRangeHeader)
        assertFalse(first.hasInvalidByteRange)

        val second = media.segments[1]
        assertEquals(5021L, second.sequenceNumber)
        assertEquals("https://cdn.example.com/live/room88/seg_5020.m4s?sign=1", second.url)
        // RFC 8216 §4.3.2.2 auto-advancing byte range offset on exact same URI: 720 + 102400 = 103120
        assertEquals(103120L, second.byteRange?.offset)
        assertEquals(98304L, second.byteRange?.length)
        assertFalse(second.hasInvalidByteRange)

        val third = media.segments[2]
        assertEquals(5022L, third.sequenceNumber)
        assertEquals("https://cdn.example.com/abs/seg_5021.m4s?sign=2", third.url)
        // RFC 8216 §4.3.2.2 forbids omitted @offset when URI differs from previous sub-range
        assertTrue(third.hasInvalidByteRange)
        assertEquals(null, third.byteRange)
    }

    @Test
    fun recorderSplicesRenewedDouyuFlvSegmentsIntoSingleValidFlvFile() {
        val seg0Bytes = buildSampleFlvSegment(videoKeyframeTs = 1000L, audioTs = 1020L, videoInterTs = 1040L)
        val seg1Bytes = buildSampleFlvSegment(videoKeyframeTs = 1000L, audioTs = 1020L, videoInterTs = 1040L) +
            makeVideoKeyframeTag(timestampMs = 2000L, marker = 0x7A) +
            makeAudioTag(timestampMs = 2020L, marker = 0x7B)

        val callFactory = fakeCallFactory { request ->
            when (request.url.encodedPath) {
                "/douyu/seg0.flv" -> binaryResponse(request, seg0Bytes)
                "/douyu/seg1.flv" -> binaryResponse(request, seg1Bytes)
                else -> errorResponse(request, 404)
            }
        }

        var writtenFile: File? = null
        val recorder = LiveStreamRecorder(
            callFactory = callFactory,
            sinkFactory = createTempSinkFactory { writtenFile = it }
        )

        val room = LiveRoom(
            platform = Platform.DOUYU,
            roomId = "9999",
            title = "斗鱼续流录制测试",
            streamerName = "TestStreamer"
        )
        val q = StreamQuality("0", "原画")
        val line = StreamLine("ws", "主线路")
        val stream0 = PlayableStream(
            platform = Platform.DOUYU,
            roomId = "9999",
            realRoomId = "9999",
            qualities = listOf(q),
            lines = listOf(line),
            currentQuality = q,
            currentLine = line,
            url = "https://edge.example.com/douyu/seg0.flv",
            format = StreamFormat.FLV,
            expiresAtEpochSec = System.currentTimeMillis() / 1000L + 290L
        )
        val stream1 = stream0.copy(url = "https://edge.example.com/douyu/seg1.flv")
        val renewCalls = AtomicInteger(0)

        recorder.startRecording(
            room = room,
            stream = stream0,
            streamRenewer = {
                if (renewCalls.incrementAndGet() == 1) stream1 else null
            }
        )

        // Wait until worker finishes reading seg0 -> renewing -> reading seg1 -> EOF
        val deadline = System.currentTimeMillis() + 3_000L
        while (recorder.isRecording && System.currentTimeMillis() < deadline) {
            Thread.sleep(25L)
        }
        val item = recorder.stopRecording()
        assertNotNull(item)
        assertTrue(recorder.state.value is RecordingState.Saved)
        assertTrue(item!!.fileName.endsWith(".flv"))
        assertTrue(renewCalls.get() >= 1)

        val recordedBytes = writtenFile!!.readBytes()
        assertEquals(recordedBytes.size.toLong(), item.sizeBytes)

        // Parse entire recorded file with FlvDemuxer: must have 1 valid header and deduplicated tags!
        val demux = FlvDemuxer()
        demux.push(recordedBytes)
        assertTrue(demux.skipHeader())
        val tags = ArrayList<Long>()
        while (true) {
            val tag = demux.nextTag() ?: break
            tags.add(tag.timestampMs)
        }
        // seg0: [0(seqV), 0(seqA), 1000(keyV), 1020(A), 1040(interV)] + seg1 spliced: [2000(keyV), 2020(A)]
        assertEquals(listOf(0L, 0L, 1000L, 1020L, 1040L, 2000L, 2020L), tags)
    }

    @Test
    fun recorderPollsFmp4HlsPlaylistWritesInitMapOnceAndDeduplicatesSegments() {
        val pollCounter = AtomicInteger(0)
        val playlistPoll1 = """
            #EXTM3U
            #EXT-X-TARGETDURATION:1
            #EXT-X-MEDIA-SEQUENCE:100
            #EXT-X-MAP:URI="init.mp4"
            #EXTINF:1.0,
            seg100.m4s
            #EXTINF:1.0,
            seg101.m4s
        """.trimIndent()

        val playlistPoll2 = """
            #EXTM3U
            #EXT-X-TARGETDURATION:1
            #EXT-X-MEDIA-SEQUENCE:101
            #EXT-X-MAP:URI="init.mp4"
            #EXTINF:1.0,
            seg101.m4s
            #EXTINF:1.0,
            seg102.m4s
            #EXT-X-ENDLIST
        """.trimIndent()

        val callFactory = fakeCallFactory { request ->
            when (request.url.encodedPath) {
                "/bili/live.m3u8" -> {
                    val body = if (pollCounter.incrementAndGet() == 1) playlistPoll1 else playlistPoll2
                    textResponse(request, body)
                }
                "/bili/init.mp4" -> binaryResponse(request, "INIT|".toByteArray())
                "/bili/seg100.m4s" -> binaryResponse(request, "S100|".toByteArray())
                "/bili/seg101.m4s" -> binaryResponse(request, "S101|".toByteArray())
                "/bili/seg102.m4s" -> binaryResponse(request, "S102".toByteArray())
                else -> errorResponse(request, 404)
            }
        }

        var writtenFile: File? = null
        val recorder = LiveStreamRecorder(
            callFactory = callFactory,
            sinkFactory = createTempSinkFactory { writtenFile = it }
        )

        val room = LiveRoom(
            platform = Platform.BILIBILI,
            roomId = "6",
            title = "B站 fMP4 录制测试",
            streamerName = "BiliOfficial",
            status = LiveStatus.LIVE
        )
        val q = StreamQuality("10000", "原画")
        val line = StreamLine("gotcha04", "主干 HLS")
        val stream = PlayableStream(
            platform = Platform.BILIBILI,
            roomId = "6",
            realRoomId = "6",
            qualities = listOf(q),
            lines = listOf(line),
            currentQuality = q,
            currentLine = line,
            url = "https://cn-gotcha04.bilivideo.com/bili/live.m3u8",
            format = StreamFormat.HLS
        )

        recorder.startRecording(room = room, stream = stream)

        val deadline = System.currentTimeMillis() + 4_000L
        while (recorder.isRecording && System.currentTimeMillis() < deadline) {
            Thread.sleep(30L)
        }
        val saved = recorder.stopRecording()
        assertNotNull(saved)
        assertTrue("fMP4 HLS with #EXT-X-MAP must save as .mp4", saved!!.fileName.endsWith(".mp4"))
        assertArrayEquals("INIT|S100|S101|S102".toByteArray(), writtenFile!!.readBytes())
    }

    @Test
    fun networkClientFactoryRoutesTwitchAndKickHlsCdnsToHttp2ApiClient() {
        val twitchUsher = Request.Builder()
            .url("https://usher.ttvnw.net/api/channel/hls/shroud.m3u8?token=abc&sig=123")
            .build()
        val twitchWeaverExtensionless = Request.Builder()
            .url("https://video-weaver.sjc05.hls.ttvnw.net/v1/playlist/CpAF7aBcDeFgHiJkLmNoPqRsTuVwXyZ")
            .build()
        val twitchEdgeSegmentExtensionless = Request.Builder()
            .url("https://video-edge-c2a508.pdx01.abs.hls.ttvnw.net/v1/segment/CpEB9zYxWvUtSrQpOnMlKjIhGfEdCbA")
            .build()
        val kickIvsPlaylist = Request.Builder()
            .url("https://fa723fc1b171.us-west-2.playback.live-video.net/api/video/v1/us-west-2.channel.m3u8")
            .build()
        val kickIvsOpaqueSegment = Request.Builder()
            .url("https://edge.us-west-2.playback.live-video.net/v1/segment/opaque_ivs_chunk_001")
            .build()

        for (req in listOf(
            twitchUsher,
            twitchWeaverExtensionless,
            twitchEdgeSegmentExtensionless,
            kickIvsPlaylist,
            kickIvsOpaqueSegment
        )) {
            assertFalse("Expected HTTP/2 non-FLV classification for ${req.url}", NetworkClientFactory.isFlvStreamRequest(req))
            assertSame(NetworkClientFactory.apiClient, NetworkClientFactory.selectStreamClient(req))
        }

        val flvReq = Request.Builder()
            .url("https://tx.flv.huya.com/src/12345.flv?wsSecret=abc")
            .build()
        assertTrue(NetworkClientFactory.isFlvStreamRequest(flvReq))
        assertSame(NetworkClientFactory.flvStreamClient, NetworkClientFactory.selectStreamClient(flvReq))
    }

    @Test
    fun masterPlaylistBestVariantExcludesAudioOnlyVariantsAndSelects4kOr1080pVideo() {
        // Case 1: audio_only appears with high/misleading bandwidth alongside 1080p60 AVC and 4K60 AV1/HEVC
        val twitchAnd4kMaster = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=99000000,CODECS="mp4a.40.2",VIDEO="audio_only"
            https://video-weaver.sjc05.hls.ttvnw.net/v1/playlist/audio_only.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=6200000,RESOLUTION=1920x1080,CODECS="avc1.64002a,mp4a.40.2",VIDEO="1080p60"
            https://video-weaver.sjc05.hls.ttvnw.net/v1/playlist/1080p60.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=14500000,RESOLUTION=3840x2160,CODECS="av01.0.12M.08,mp4a.40.2",VIDEO="2160p60"
            https://video-weaver.sjc05.hls.ttvnw.net/v1/playlist/4k60_av1.m3u8
        """.trimIndent()

        val parsed4k = HlsPlaylistParser.parse(
            playlistText = twitchAnd4kMaster,
            baseUrl = "https://usher.ttvnw.net/api/channel/hls/shroud.m3u8"
        ) as HlsPlaylistParser.HlsParsedPlaylist.Master
        val best4k = parsed4k.bestVariant()
        assertNotNull(best4k)
        assertFalse(best4k!!.isAudioOnly)
        assertEquals("3840x2160", best4k.resolution)
        assertEquals("https://video-weaver.sjc05.hls.ttvnw.net/v1/playlist/4k60_av1.m3u8", best4k.url)

        // Case 2: Video variant omits BANDWIDTH (=0) and RESOLUTION, identified purely via HEVC/VP9 codec, while audio_only has 256kbps
        val codecOnlyVideoMaster = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=256000,CODECS="mp4a.40.2"
            audio_aac.m3u8
            #EXT-X-STREAM-INF:CODECS="hvc1.1.6.L120.90,mp4a.40.2"
            1080p_hevc.m3u8
        """.trimIndent()
        val parsedHevc = HlsPlaylistParser.parse(
            playlistText = codecOnlyVideoMaster,
            baseUrl = "https://live-video.net/channel/master.m3u8"
        ) as HlsPlaylistParser.HlsParsedPlaylist.Master
        val bestHevc = parsedHevc.bestVariant()
        assertNotNull(bestHevc)
        assertEquals("https://live-video.net/channel/1080p_hevc.m3u8", bestHevc!!.url)

        // Case 3: Pure audio radio stream where ALL variants are audio_only falls back to highest-bitrate audio variant
        val pureAudioMaster = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=64000,CODECS="mp4a.40.5"
            audio_low.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=160000,CODECS="mp4a.40.2",VIDEO="audio_only"
            audio_high.m3u8
        """.trimIndent()
        val parsedAudio = HlsPlaylistParser.parse(
            playlistText = pureAudioMaster,
            baseUrl = "https://usher.ttvnw.net/api/channel/hls/radio.m3u8"
        ) as HlsPlaylistParser.HlsParsedPlaylist.Master
        val bestAudio = parsedAudio.bestVariant()
        assertNotNull(bestAudio)
        assertTrue(bestAudio!!.isAudioOnly)
        assertEquals(160_000L, bestAudio.bandwidth)
        assertEquals("https://usher.ttvnw.net/api/channel/hls/audio_high.m3u8", bestAudio.url)
    }

    @Test
    fun recorderContinuesAcrossHlsSessionRenewalAndMediaSequenceResetFrom300To1WithoutDroppingOrDuplicatingSegments() {
        val session1Polls = AtomicInteger(0)
        val session2Polls = AtomicInteger(0)

        // Session 1 at #EXT-X-MEDIA-SEQUENCE:300 (segments 300, 301), then expires with HTTP 403
        val session1MediaPoll1 = """
            #EXTM3U
            #EXT-X-TARGETDURATION:1
            #EXT-X-MEDIA-SEQUENCE:300
            #EXTINF:1.0,
            https://edge-a.ttvnw.net/live/channel/seg_300.ts?sig=old1
            #EXTINF:1.0,
            https://edge-a.ttvnw.net/live/channel/seg_301.ts?sig=old1
        """.trimIndent()

        // Renewed Session 2 resolves to the same media playlist resource with a refreshed token
        // and resets #EXT-X-MEDIA-SEQUENCE from 300 -> 1, with seg_301 overlapping across reconnect!
        val session2Master = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=256000,CODECS="mp4a.40.2",VIDEO="audio_only"
            https://video-weaver.sjc05.hls.ttvnw.net/weaver/session_audio.m3u8?token=new2
            #EXT-X-STREAM-INF:BANDWIDTH=8000000,RESOLUTION=1920x1080,CODECS="avc1.64002a,mp4a.40.2"
            https://video-weaver.sjc05.hls.ttvnw.net/weaver/session_1080p.m3u8?token=new2
        """.trimIndent()

        val session2MediaPoll1 = """
            #EXTM3U
            #EXT-X-TARGETDURATION:1
            #EXT-X-MEDIA-SEQUENCE:1
            #EXTINF:1.0,
            https://edge-a.ttvnw.net/live/channel/seg_301.ts?sig=new2
            #EXTINF:1.0,
            https://edge-a.ttvnw.net/live/channel/seg_new_1.ts?sig=new2
            #EXTINF:1.0,
            https://edge-a.ttvnw.net/live/channel/seg_new_2.ts?sig=new2
        """.trimIndent()

        val session2MediaPoll2 = """
            #EXTM3U
            #EXT-X-TARGETDURATION:1
            #EXT-X-MEDIA-SEQUENCE:2
            #EXTINF:1.0,
            https://edge-a.ttvnw.net/live/channel/seg_new_1.ts?sig=new2
            #EXTINF:1.0,
            https://edge-a.ttvnw.net/live/channel/seg_new_2.ts?sig=new2
            #EXTINF:1.0,
            https://edge-a.ttvnw.net/live/channel/seg_new_3.ts?sig=new2
            #EXT-X-ENDLIST
        """.trimIndent()

        val callFactory = fakeCallFactory { request ->
            when (request.url.encodedPath) {
                "/weaver/session_1080p.m3u8" -> {
                    val token = request.url.queryParameter("token")
                    if (token == "old1") {
                        if (session1Polls.incrementAndGet() == 1) {
                            textResponse(request, session1MediaPoll1)
                        } else {
                            errorResponse(request, 403)
                        }
                    } else {
                        val body = if (session2Polls.incrementAndGet() == 1) session2MediaPoll1 else session2MediaPoll2
                        textResponse(request, body)
                    }
                }
                "/usher/master_v2.m3u8" -> textResponse(request, session2Master)
                "/live/channel/seg_300.ts" -> binaryResponse(request, "S300|".toByteArray())
                "/live/channel/seg_301.ts" -> binaryResponse(request, "S301|".toByteArray())
                "/live/channel/seg_new_1.ts" -> binaryResponse(request, "N1|".toByteArray())
                "/live/channel/seg_new_2.ts" -> binaryResponse(request, "N2|".toByteArray())
                "/live/channel/seg_new_3.ts" -> binaryResponse(request, "N3".toByteArray())
                else -> errorResponse(request, 404)
            }
        }

        var writtenFile: File? = null
        val recorder = LiveStreamRecorder(
            callFactory = callFactory,
            sinkFactory = createTempSinkFactory { writtenFile = it }
        )

        val room = LiveRoom(
            platform = Platform.TWITCH,
            roomId = "shroud",
            title = "Twitch HLS Session Renewal Test",
            streamerName = "shroud",
            status = LiveStatus.LIVE
        )
        val q = StreamQuality("1080p60", "1080p60")
        val line = StreamLine("ttvnw", "Twitch HLS")
        val initialStream = PlayableStream(
            platform = Platform.TWITCH,
            roomId = "shroud",
            realRoomId = "shroud",
            qualities = listOf(q),
            lines = listOf(line),
            currentQuality = q,
            currentLine = line,
            url = "https://video-weaver.sjc05.hls.ttvnw.net/weaver/session_1080p.m3u8?token=old1",
            format = StreamFormat.HLS
        )
        val renewedStream = initialStream.copy(
            url = "https://usher.ttvnw.net/usher/master_v2.m3u8"
        )
        val renewCount = AtomicInteger(0)

        recorder.startRecording(
            room = room,
            stream = initialStream,
            streamRenewer = {
                if (renewCount.incrementAndGet() == 1) renewedStream else null
            }
        )

        val deadline = System.currentTimeMillis() + 5_000L
        while (recorder.isRecording && System.currentTimeMillis() < deadline) {
            Thread.sleep(25L)
        }
        val saved = recorder.stopRecording()
        assertNotNull(saved)
        assertTrue(saved!!.fileName.endsWith(".ts"))
        assertEquals(1, renewCount.get())
        // seg_300 & seg_301 written once, overlapping seg_301 in Session 2 deduplicated, N1..N3 written without deadlock!
        assertEquals("S300|S301|N1|N2|N3", writtenFile!!.readText())

        // Also verify RecentSegmentKeyRing enforces exact capacity 16 FIFO eviction
        val ring = LiveStreamRecorder.RecentSegmentKeyRing(capacity = 16)
        for (i in 1..20) {
            ring.add("/live/seg_$i.ts")
        }
        assertEquals(16, ring.size)
        for (evictedIdx in 1..4) {
            assertFalse(ring.contains("/live/seg_$evictedIdx.ts"))
        }
        for (keptIdx in 5..20) {
            assertTrue(ring.contains("/live/seg_$keptIdx.ts"))
        }
    }

    @Test
    fun recorderRecoversWhenUpstreamHlsMediaSequenceResetsFrom300To1InPlace() {
        val pollCount = AtomicInteger(0)
        val poll1 = """
            #EXTM3U
            #EXT-X-TARGETDURATION:1
            #EXT-X-MEDIA-SEQUENCE:300
            #EXTINF:1.0,
            chunk_300.ts
            #EXTINF:1.0,
            chunk_301.ts
        """.trimIndent()

        val poll2AfterReset = """
            #EXTM3U
            #EXT-X-TARGETDURATION:1
            #EXT-X-MEDIA-SEQUENCE:1
            #EXTINF:1.0,
            reset_1.ts
            #EXTINF:1.0,
            reset_2.ts
            #EXT-X-ENDLIST
        """.trimIndent()

        val callFactory = fakeCallFactory { request ->
            when (request.url.encodedPath) {
                "/kick/live.m3u8" -> {
                    val body = if (pollCount.incrementAndGet() == 1) poll1 else poll2AfterReset
                    textResponse(request, body)
                }
                "/kick/chunk_300.ts" -> binaryResponse(request, "C300|".toByteArray())
                "/kick/chunk_301.ts" -> binaryResponse(request, "C301|".toByteArray())
                "/kick/reset_1.ts" -> binaryResponse(request, "R1|".toByteArray())
                "/kick/reset_2.ts" -> binaryResponse(request, "R2".toByteArray())
                else -> errorResponse(request, 404)
            }
        }

        var writtenFile: File? = null
        val recorder = LiveStreamRecorder(
            callFactory = callFactory,
            sinkFactory = createTempSinkFactory { writtenFile = it }
        )

        val room = LiveRoom(
            platform = Platform.KICK,
            roomId = "xqc",
            title = "Kick Sequence Reset Test",
            streamerName = "xQc",
            status = LiveStatus.LIVE
        )
        val q = StreamQuality("1080p60", "1080p60")
        val line = StreamLine("ivs", "AWS IVS")
        val stream = PlayableStream(
            platform = Platform.KICK,
            roomId = "xqc",
            realRoomId = "xqc",
            qualities = listOf(q),
            lines = listOf(line),
            currentQuality = q,
            currentLine = line,
            url = "https://edge.playback.live-video.net/kick/live.m3u8",
            format = StreamFormat.HLS
        )

        recorder.startRecording(room = room, stream = stream)
        val deadline = System.currentTimeMillis() + 4_000L
        while (recorder.isRecording && System.currentTimeMillis() < deadline) {
            Thread.sleep(25L)
        }
        val saved = recorder.stopRecording()
        assertNotNull(saved)
        assertEquals("C300|C301|R1|R2", writtenFile!!.readText())
    }

    @Test
    fun stoppingMidStandaloneHlsSegmentDiscardsPartialTailAndSupportsSessionScopedResetState() {
        val playlist = """
            #EXTM3U
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:1
            #EXTINF:2.0,
            seg_1.ts
            #EXTINF:2.0,
            seg_2.ts
        """.trimIndent()

        val seg2PipeOut = PipedOutputStream()
        val seg2PipeIn = PipedInputStream(seg2PipeOut, 64 * 1024)
        val seg2Started = CountDownLatch(1)

        val callFactory = fakeCallFactory { request ->
            when (request.url.encodedPath) {
                "/live/index.m3u8" -> textResponse(request, playlist)
                "/live/seg_1.ts" -> binaryResponse(request, "COMPLETE_SEG_1|".toByteArray())
                "/live/seg_2.ts" -> {
                    seg2Started.countDown()
                    val body = seg2PipeIn.source().buffer()
                        .asResponseBody("video/mp2t".toMediaType(), 64 * 1024L)
                    Response.Builder()
                        .request(request)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(body)
                        .build()
                }
                else -> errorResponse(request, 404)
            }
        }

        var writtenFile: File? = null
        val recorder = LiveStreamRecorder(
            callFactory = callFactory,
            sinkFactory = createTempSinkFactory { writtenFile = it }
        )

        val room = LiveRoom(
            platform = Platform.TWITCH,
            roomId = "atomic_stop_test",
            title = "Atomic Segment Stop Test",
            streamerName = "Tester",
            status = LiveStatus.LIVE
        )
        val q = StreamQuality("1080p", "1080p")
        val line = StreamLine("primary", "Primary")
        val stream = PlayableStream(
            platform = Platform.TWITCH,
            roomId = "atomic_stop_test",
            realRoomId = "atomic_stop_test",
            qualities = listOf(q),
            lines = listOf(line),
            currentQuality = q,
            currentLine = line,
            url = "https://cdn.example.com/live/index.m3u8",
            format = StreamFormat.HLS
        )

        recorder.startRecording(room = room, stream = stream)
        val startedSessionId = recorder.activeSessionId
        assertNotNull(startedSessionId)

        // Wait until seg_1.ts is committed and seg_2.ts has begun streaming partial bytes
        assertTrue(seg2Started.await(3, TimeUnit.SECONDS))
        seg2PipeOut.write("HALF_CORRUPT_TAIL_BYTES".toByteArray())
        seg2PipeOut.flush()
        Thread.sleep(60L)

        // User taps Stop mid-segment -> partial seg_2.ts bytes MUST be discarded, leaving file aligned on seg_1.ts!
        recorder.prepareStop()
        val _ = runCatching { seg2PipeOut.close() }
        val saved = recorder.stopRecording()

        assertNotNull(saved)
        assertEquals(startedSessionId, saved!!.id)
        assertEquals(startedSessionId, recorder.currentOrLastSessionId)
        assertEquals("COMPLETE_SEG_1|", writtenFile!!.readText())
        assertEquals("COMPLETE_SEG_1|".length.toLong(), saved.sizeBytes)

        // Session-scoped resetState ignores mismatched session IDs and resets only when session ID matches
        recorder.resetState(expectedSessionId = "stale-other-session-id")
        assertTrue(
            "Mismatched expectedSessionId must not clobber current Saved state",
            recorder.state.value is RecordingState.Saved
        )
        recorder.resetState(expectedSessionId = saved.id)
        assertEquals(RecordingState.Idle, recorder.state.value)
    }

    @Test
    fun round15ExtXDefineSupportsNameValueQueryParamImportAndMarksUnresolvedVariables() {
        // 1. Master with NAME/VALUE + QUERYPARAM, plus EXT-X-MEDIA & EXT-X-STREAM-INF substitution
        val masterText = """
            #EXTM3U
            #EXT-X-VERSION:8
            #EXT-X-DEFINE:NAME="clip",VALUE="segment40"
            #EXT-X-DEFINE:NAME="grp",VALUE="aud_main"
            #EXT-X-DEFINE:QUERYPARAM="dir"
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="${'$'}grp",NAME="Muxed",DEFAULT=YES
            #EXT-X-STREAM-INF:BANDWIDTH=4000000,RESOLUTION=1920x1080,CODECS="avc1.64002a,mp4a.40.2",AUDIO="${'$'}grp"
            ${'$'}dir/media.m3u8?tok=abc99
        """.trimIndent()
            .replace("\$grp", "{\$grp}")
            .replace("\$dir", "{\$dir}")

        val masterParsed = HlsPlaylistParser.parse(
            playlistText = masterText,
            baseUrl = "https://cdn.example.com/hls/master.m3u8?dir=v7"
        ) as HlsPlaylistParser.HlsParsedPlaylist.Master

        assertFalse(masterParsed.hasUnresolvedVariables)
        assertEquals("segment40", masterParsed.definedVariables["clip"])
        assertEquals("aud_main", masterParsed.definedVariables["grp"])
        assertEquals("v7", masterParsed.definedVariables["dir"])
        assertEquals(1, masterParsed.variants.size)
        assertEquals(
            "https://cdn.example.com/hls/v7/media.m3u8?tok=abc99",
            masterParsed.variants[0].url
        )
        assertEquals("aud_main", masterParsed.variants[0].audioGroupId)
        assertFalse(masterParsed.hasExternalDemuxedAudio)

        // 2. Media with IMPORT + QUERYPARAM + NAME/VALUE across URI, EXT-X-MAP, EXT-X-PART,
        //    EXT-X-PRELOAD-HINT, and EXT-X-BYTERANGE
        val mediaText = """
            #EXTM3U
            #EXT-X-VERSION:8
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:40
            #EXT-X-DEFINE:IMPORT="clip"
            #EXT-X-DEFINE:QUERYPARAM="tok"
            #EXT-X-DEFINE:NAME="initRange",VALUE="512@0"
            #EXT-X-DEFINE:NAME="segRange",VALUE="1024@512"
            #EXT-X-DEFINE:NAME="partName",VALUE="part41_0"
            #EXT-X-MAP:URI="init_${'$'}tok.mp4",BYTERANGE="${'$'}initRange"
            #EXT-X-BYTERANGE:${'$'}segRange
            #EXTINF:2.0,
            ${'$'}clip.m4s?t=${'$'}tok
            #EXT-X-PART:DURATION=0.5,URI="${'$'}partName.m4s",INDEPENDENT=YES
            #EXT-X-PRELOAD-HINT:TYPE=PART,URI="hint_${'$'}tok.m4s"
        """.trimIndent()
            .replace("\$tok", "{\$tok}")
            .replace("\$initRange", "{\$initRange}")
            .replace("\$segRange", "{\$segRange}")
            .replace("\$clip", "{\$clip}")
            .replace("\$partName", "{\$partName}")

        val mediaParsed = HlsPlaylistParser.parse(
            playlistText = mediaText,
            baseUrl = "https://cdn.example.com/hls/v7/media.m3u8?tok=abc99",
            inheritedVariables = masterParsed.definedVariables
        ) as HlsPlaylistParser.HlsParsedPlaylist.Media

        assertFalse(mediaParsed.hasUnresolvedVariables)
        assertEquals(
            "https://cdn.example.com/hls/v7/init_abc99.mp4",
            mediaParsed.latestInitMap?.url
        )
        assertEquals(
            HlsPlaylistParser.HlsByteRange(length = 512L, offset = 0L),
            mediaParsed.latestInitMap?.byteRange
        )
        assertEquals(1, mediaParsed.segments.size)
        assertEquals(
            "https://cdn.example.com/hls/v7/segment40.m4s?t=abc99",
            mediaParsed.segments[0].url
        )
        assertEquals(
            HlsPlaylistParser.HlsByteRange(length = 1024L, offset = 512L),
            mediaParsed.segments[0].byteRange
        )
        assertEquals(2, mediaParsed.partSegments.size)
        assertEquals(
            "https://cdn.example.com/hls/v7/part41_0.m4s",
            mediaParsed.partSegments[0].url
        )
        assertEquals(
            "https://cdn.example.com/hls/v7/hint_abc99.m4s",
            mediaParsed.partSegments[1].url
        )

        // 3. Unresolved variable reference marks hasUnresolvedVariables = true
        val unresolvedMedia = HlsPlaylistParser.parse(
            playlistText = """
                #EXTM3U
                #EXT-X-TARGETDURATION:2
                #EXT-X-MEDIA-SEQUENCE:40
                #EXT-X-DEFINE:IMPORT="missing_var"
                #EXTINF:2.0,
                {${'$'}missing_var}.ts
            """.trimIndent(),
            baseUrl = "https://cdn.example.com/hls/v7/media.m3u8",
            inheritedVariables = emptyMap()
        ) as HlsPlaylistParser.HlsParsedPlaylist.Media
        assertTrue(unresolvedMedia.hasUnresolvedVariables)
    }

    @Test
    fun round15StandaloneHlsRecorderInheritsMasterExtXDefineAcrossPolls() {
        val masterPlaylist = """
            #EXTM3U
            #EXT-X-VERSION:8
            #EXT-X-DEFINE:NAME="prefix",VALUE="clip"
            #EXT-X-STREAM-INF:BANDWIDTH=3000000,RESOLUTION=1280x720,CODECS="avc1.4d401f,mp4a.40.2"
            media.m3u8?tok=s1
        """.trimIndent()
        val mediaPoll1 = """
            #EXTM3U
            #EXT-X-VERSION:8
            #EXT-X-TARGETDURATION:1
            #EXT-X-MEDIA-SEQUENCE:40
            #EXT-X-DEFINE:IMPORT="prefix"
            #EXT-X-DEFINE:QUERYPARAM="tok"
            #EXTINF:1.0,
            {${'$'}prefix}_40_{${'$'}tok}.ts
        """.trimIndent()
        val mediaPoll2 = """
            #EXTM3U
            #EXT-X-VERSION:8
            #EXT-X-TARGETDURATION:1
            #EXT-X-MEDIA-SEQUENCE:40
            #EXT-X-DEFINE:IMPORT="prefix"
            #EXT-X-DEFINE:QUERYPARAM="tok"
            #EXTINF:1.0,
            {${'$'}prefix}_40_{${'$'}tok}.ts
            #EXTINF:1.0,
            {${'$'}prefix}_41_{${'$'}tok}.ts
            #EXT-X-ENDLIST
        """.trimIndent()

        val mediaFetches = java.util.concurrent.atomic.AtomicInteger(0)
        val callFactory = fakeCallFactory { req ->
            when (req.url.encodedPath) {
                "/live/master.m3u8" -> textResponse(req, masterPlaylist)
                "/live/media.m3u8" -> {
                    val text = if (mediaFetches.incrementAndGet() == 1) mediaPoll1 else mediaPoll2
                    textResponse(req, text)
                }
                "/live/clip_40_s1.ts" -> binaryResponse(req, "SEG40|".toByteArray())
                "/live/clip_41_s1.ts" -> binaryResponse(req, "SEG41|".toByteArray())
                else -> errorResponse(req, 404)
            }
        }

        var writtenFile: File? = null
        val recorder = LiveStreamRecorder(
            callFactory = callFactory,
            sinkFactory = createTempSinkFactory { writtenFile = it }
        )
        val room = LiveRoom(
            platform = Platform.TWITCH,
            roomId = "define_standalone",
            title = "EXT-X-DEFINE Standalone",
            streamerName = "Tester",
            status = LiveStatus.LIVE
        )
        val q = StreamQuality("720p", "720p")
        val l = StreamLine("primary", "Primary")
        val stream = PlayableStream(
            platform = Platform.TWITCH,
            roomId = "define_standalone",
            realRoomId = "define_standalone",
            qualities = listOf(q),
            lines = listOf(l),
            currentQuality = q,
            currentLine = l,
            url = "https://cdn.example.com/live/master.m3u8",
            format = StreamFormat.HLS
        )

        recorder.startRecording(room = room, stream = stream)
        val deadline = System.currentTimeMillis() + 5_000L
        while (recorder.isRecording && System.currentTimeMillis() < deadline) {
            Thread.sleep(20L)
        }
        val state = recorder.state.value
        assertTrue("Expected Saved, got $state", state is RecordingState.Saved)
        val saved = state as RecordingState.Saved
        assertFalse("Standalone EXT-X-DEFINE IMPORT across polls MUST NOT be partial", saved.isPartial)
        assertNull(saved.warning)
        assertEquals("SEG40|SEG41|", writtenFile!!.readText())
    }

    @Test
    fun round16QueryParamPreservesLiteralPlusAndPerformsRfc3986PercentDecodingOnce() {
        val playlistText = """
            #EXTM3U
            #EXT-X-VERSION:8
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:10
            #EXT-X-DEFINE:QUERYPARAM="clip"
            #EXTINF:2.0,
            {${'$'}clip}.ts
        """.trimIndent()

        // 1. Literal '+' in query parameter MUST remain literal '+' (NOT turned into space / %20!)
        val literalPlusParsed = HlsPlaylistParser.parse(
            playlistText = playlistText,
            baseUrl = "https://cdn.example/live.m3u8?clip=a+b"
        ) as HlsPlaylistParser.HlsParsedPlaylist.Media
        assertFalse(literalPlusParsed.hasUnresolvedVariables)
        assertEquals("https://cdn.example/a+b.ts", literalPlusParsed.segments.single().url)

        // 2. Percent-encoded %2B decodes once to '+'
        val encodedPlusParsed = HlsPlaylistParser.parse(
            playlistText = playlistText,
            baseUrl = "https://cdn.example/live.m3u8?clip=a%2Bb"
        ) as HlsPlaylistParser.HlsParsedPlaylist.Media
        assertFalse(encodedPlusParsed.hasUnresolvedVariables)
        assertEquals("https://cdn.example/a+b.ts", encodedPlusParsed.segments.single().url)

        // 3. Percent-encoded %20 decodes once to space ' ' (resolved in URI path as %20)
        val encodedSpaceParsed = HlsPlaylistParser.parse(
            playlistText = playlistText,
            baseUrl = "https://cdn.example/live.m3u8?clip=a%20b"
        ) as HlsPlaylistParser.HlsParsedPlaylist.Media
        assertFalse(encodedSpaceParsed.hasUnresolvedVariables)
        assertEquals("https://cdn.example/a%20b.ts", encodedSpaceParsed.segments.single().url)

        // 4. Multi-byte UTF-8, percent-encoded parameter name, malformed %ZZ preserved literally,
        //    and double-encoded %252B decoded strictly ONCE
        assertEquals("中+ v1", HlsPlaylistParser.percentDecodeRfc3986("%E4%B8%AD%2B%20v1"))
        assertEquals("a+b%ZZ%2", HlsPlaylistParser.percentDecodeRfc3986("a+b%ZZ%2"))
        assertEquals("a%2Bb", HlsPlaylistParser.percentDecodeRfc3986("a%252Bb"))
        val encodedKeyParsed = HlsPlaylistParser.parse(
            playlistText = playlistText,
            baseUrl = "https://cdn.example/live.m3u8?c%6cip=%E4%B8%AD+1"
        ) as HlsPlaylistParser.HlsParsedPlaylist.Media
        assertFalse(encodedKeyParsed.hasUnresolvedVariables)
        assertEquals("https://cdn.example/%E4%B8%AD+1.ts", encodedKeyParsed.segments.single().url)

        // 5. End-to-end alignment across standalone LiveStreamRecorder AND HlsStreamTapHub with clip=a+b
        val endListText = "$playlistText\n#EXT-X-ENDLIST"
        val hub = io.github.kasuganobot.stream.player.HlsStreamTapHub()
        hub.ensureInitialSourceGeneration(1L)
        hub.onPlaylistLoaded(
            sourceGeneration = 1L,
            requestUrl = "https://cdn.example/live.m3u8?clip=a+b",
            resolvedUrl = "https://cdn.example/live.m3u8?clip=a+b",
            rawText = endListText
        )
        assertFalse(hub.currentScopeHasUnresolvedPlaylistVariables)
        val plusSeg = hub.findMediaSegment("https://cdn.example/a+b.ts", "https://cdn.example/a+b.ts", null)
        assertNotNull(
            "HlsStreamTapHub MUST register literal '+' segment a+b.ts via RFC fallback",
            plusSeg
        )
        assertEquals("https://cdn.example/a+b.ts", plusSeg!!.url)
        val media3SpaceAlias = hub.findMediaSegment("https://cdn.example/a%20b.ts", "https://cdn.example/a%20b.ts", null)
        assertNotNull(
            "HlsStreamTapHub MUST also register Media3 1.11.1 Uri.getQueryParameter('+') -> a%20b.ts with its own identity",
            media3SpaceAlias
        )
        assertEquals("https://cdn.example/a%20b.ts", media3SpaceAlias!!.url)
        assertEquals(plusSeg.sequenceNumber, media3SpaceAlias.sequenceNumber)
        assertNull(
            "Percent-encoded clip=a%2Bb MUST NOT produce a Media3 space alias",
            encodedPlusParsed.segments.single().media3CompatUrl
        )

        val callFactory = fakeCallFactory { req ->
            when (req.url.encodedPath) {
                "/live.m3u8" -> textResponse(req, endListText)
                "/a+b.ts" -> binaryResponse(req, "PLUS_SEG|".toByteArray())
                else -> errorResponse(req, 404)
            }
        }
        var writtenFile: File? = null
        val recorder = LiveStreamRecorder(
            callFactory = callFactory,
            sinkFactory = createTempSinkFactory { writtenFile = it }
        )
        val room = LiveRoom(
            platform = Platform.TWITCH,
            roomId = "queryparam_plus",
            title = "QUERYPARAM Literal Plus",
            streamerName = "Tester",
            status = LiveStatus.LIVE
        )
        val q = StreamQuality("720p", "720p")
        val l = StreamLine("primary", "Primary")
        val stream = PlayableStream(
            platform = Platform.TWITCH,
            roomId = "queryparam_plus",
            realRoomId = "queryparam_plus",
            qualities = listOf(q),
            lines = listOf(l),
            currentQuality = q,
            currentLine = l,
            url = "https://cdn.example/live.m3u8?clip=a+b",
            format = StreamFormat.HLS
        )
        recorder.startRecording(room = room, stream = stream)
        val deadline = System.currentTimeMillis() + 5_000L
        while (recorder.isRecording && System.currentTimeMillis() < deadline) {
            Thread.sleep(20L)
        }
        val state = recorder.state.value
        assertTrue("Expected Saved, got $state", state is RecordingState.Saved)
        val saved = state as RecordingState.Saved
        assertFalse(saved.isPartial)
        assertNull(saved.warning)
        assertEquals("PLUS_SEG|", writtenFile!!.readText())
    }

    @Test
    fun round17ExtXDefineQueryParamRejectsIllegalControlQuoteAndInvalidUtf8WithoutFabricatingUri() {
        val playlistText = """
            #EXTM3U
            #EXT-X-VERSION:8
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:40
            #EXT-X-DEFINE:QUERYPARAM="clip"
            #EXTINF:2.0,
            {${'$'}clip}.ts
        """.trimIndent()

        // 1. Exact Codex P2-5 Repro: %0A (\n), %0D (\r), %22 ("), %00 (NUL), %09 (\t), %7F (DEL),
        //    invalid UTF-8 (%FF, %E4%B8), and malformed %ZZ MUST all be rejected without fabricating ab.ts!
        val illegalQueryValues = listOf(
            "a%0Ab",
            "a%0Db",
            "a%22b",
            "a%00b",
            "a%09b",
            "a%7Fb",
            "a%FFb",
            "a%E4%B8b",
            "a%ZZb"
        )
        for (badValue in illegalQueryValues) {
            val parsed = HlsPlaylistParser.parse(
                playlistText = playlistText,
                baseUrl = "https://cdn.example/live.m3u8?clip=$badValue"
            ) as HlsPlaylistParser.HlsParsedPlaylist.Media
            assertTrue(
                "Illegal QUERYPARAM clip=$badValue MUST set hasUnresolvedVariables == true",
                parsed.hasUnresolvedVariables
            )
            assertTrue(
                "Illegal QUERYPARAM clip=$badValue MUST NOT register fabricated segment (got ${parsed.segments})",
                parsed.segments.isEmpty()
            )
        }

        // 2. Valid queryparam values (a+b, a%2Bb, a%20b) continue to resolve cleanly
        val validPlus = HlsPlaylistParser.parse(
            playlistText = playlistText,
            baseUrl = "https://cdn.example/live.m3u8?clip=a+b"
        ) as HlsPlaylistParser.HlsParsedPlaylist.Media
        assertFalse(validPlus.hasUnresolvedVariables)
        assertEquals("https://cdn.example/a+b.ts", validPlus.segments.single().url)

        val validEncodedPlus = HlsPlaylistParser.parse(
            playlistText = playlistText,
            baseUrl = "https://cdn.example/live.m3u8?clip=a%2Bb"
        ) as HlsPlaylistParser.HlsParsedPlaylist.Media
        assertFalse(validEncodedPlus.hasUnresolvedVariables)
        assertEquals("https://cdn.example/a+b.ts", validEncodedPlus.segments.single().url)

        val validEncodedSpace = HlsPlaylistParser.parse(
            playlistText = playlistText,
            baseUrl = "https://cdn.example/live.m3u8?clip=a%20b"
        ) as HlsPlaylistParser.HlsParsedPlaylist.Media
        assertFalse(validEncodedSpace.hasUnresolvedVariables)
        assertEquals("https://cdn.example/a%20b.ts", validEncodedSpace.segments.single().url)

        // 3. NAME/VALUE & IMPORT also reject illegal control/quote characters, and sequence numbers
        //    of subsequent valid segments stay strictly accurate when an earlier segment is skipped!
        val mixedPlaylist = """
            #EXTM3U
            #EXT-X-VERSION:8
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:39
            #EXT-X-DEFINE:QUERYPARAM="clip"
            #EXT-X-DEFINE:NAME="tabVal",VALUE="bad	val"
            #EXT-X-DEFINE:IMPORT="impBad"
            #EXTINF:2.0,
            seg39.ts
            #EXTINF:2.0,
            {${'$'}clip}.ts
            #EXTINF:2.0,
            seg41.ts
        """.trimIndent()
        val mixedParsed = HlsPlaylistParser.parse(
            playlistText = mixedPlaylist,
            baseUrl = "https://cdn.example/live.m3u8?clip=a%0Ab",
            inheritedVariables = mapOf("impBad" to "bad\"quote")
        ) as HlsPlaylistParser.HlsParsedPlaylist.Media
        assertTrue(mixedParsed.hasUnresolvedVariables)
        assertEquals(listOf(39L, 41L), mixedParsed.segments.map { it.sequenceNumber })
        assertEquals(
            listOf("https://cdn.example/seg39.ts", "https://cdn.example/seg41.ts"),
            mixedParsed.segments.map { it.url }
        )

        // 4. HlsStreamTapHub: does NOT register fabricated ab.ts and flags unresolved variable drop!
        val hub = io.github.kasuganobot.stream.player.HlsStreamTapHub()
        val drops = ArrayList<String>()
        val emitted = ArrayList<io.github.kasuganobot.stream.core.platform.HlsTappedSegment>()
        hub.ensureInitialSourceGeneration(1L)
        hub.attachListener(
            object : io.github.kasuganobot.stream.core.platform.HlsStreamTapListener {
                override fun onPlaylistFormatResolved(
                    sourceGeneration: Long,
                    usesFmp4InitMap: Boolean,
                    hasIncompatibleExternalAudio: Boolean,
                    sourceScopeRevision: Long
                ) = Unit
                override fun onInitSegment(
                    sourceGeneration: Long,
                    cacheKey: String,
                    url: String,
                    byteRange: io.github.kasuganobot.stream.core.platform.HlsTapByteRange?,
                    bytes: ByteArray,
                    sourceScopeRevision: Long,
                    initCommitVersion: Long
                ) = Unit
                override fun onMediaSegment(segment: io.github.kasuganobot.stream.core.platform.HlsTappedSegment) {
                    emitted.add(segment)
                }
                override fun onMediaSegmentDropped(
                    sourceGeneration: Long,
                    reason: String,
                    sourceScopeRevision: Long
                ) {
                    drops.add(reason)
                }
                override fun onTapDetached(reason: String) = Unit
            },
            fallbackSourceGeneration = 1L
        )
        hub.onPlaylistLoaded(
            sourceGeneration = 1L,
            requestUrl = "https://cdn.example/live.m3u8?clip=a%0Ab",
            resolvedUrl = "https://cdn.example/live.m3u8?clip=a%0Ab",
            rawText = playlistText
        )
        assertTrue(hub.currentScopeHasUnresolvedPlaylistVariables)
        assertNull(
            "HlsStreamTapHub MUST NOT register fabricated ab.ts for clip=a%0Ab",
            hub.findMediaSegment("https://cdn.example/ab.ts", "https://cdn.example/ab.ts", null)
        )
        val rawAb = "FABRICATED_AB".toByteArray()
        hub.onMediaSegmentLoaded(
            sourceGeneration = 1L,
            requestUrl = "https://cdn.example/ab.ts",
            resolvedUrl = "https://cdn.example/ab.ts",
            requestByteRange = null,
            matchedAtOpen = null,
            chunks = listOf(rawAb),
            chunkLengths = intArrayOf(rawAb.size),
            totalBytes = rawAb.size,
            openedScopeRevision = hub.currentSourceScopeRevision
        )
        assertTrue("Fabricated ab.ts MUST NOT be emitted", emitted.isEmpty())
        assertEquals("Unresolved/illegal QUERYPARAM MUST emit explicit drop alert", 1, drops.size)
        assertTrue(drops.single().contains("#EXT-X-DEFINE"))

        // 5. Standalone LiveStreamRecorder: NEVER downloads fabricated ab.ts, fails when only
        //    unresolved segment exists and marks partial when mixed with valid segments!
        val abRequests = java.util.concurrent.atomic.AtomicInteger(0)
        val onlyBadEndList = "$playlistText\n#EXT-X-ENDLIST"
        val callFactoryOnlyBad = fakeCallFactory { req ->
            when (req.url.encodedPath) {
                "/live.m3u8" -> textResponse(req, onlyBadEndList)
                "/ab.ts" -> {
                    abRequests.incrementAndGet()
                    binaryResponse(req, "FABRICATED_AB".toByteArray())
                }
                else -> errorResponse(req, 404)
            }
        }
        val room = LiveRoom(
            platform = Platform.TWITCH,
            roomId = "queryparam_illegal_lf",
            title = "Illegal QUERYPARAM LF",
            streamerName = "Tester",
            status = LiveStatus.LIVE
        )
        val q = StreamQuality("720p", "720p")
        val l = StreamLine("primary", "Primary")
        val stream = PlayableStream(
            platform = Platform.TWITCH,
            roomId = "queryparam_illegal_lf",
            realRoomId = "queryparam_illegal_lf",
            qualities = listOf(q),
            lines = listOf(l),
            currentQuality = q,
            currentLine = l,
            url = "https://cdn.example/live.m3u8?clip=a%0Ab",
            format = StreamFormat.HLS
        )
        val recOnlyBad = LiveStreamRecorder(callFactoryOnlyBad, createTempSinkFactory {})
        recOnlyBad.startRecording(room = room, stream = stream)
        val dl1 = System.currentTimeMillis() + 5_000L
        while (recOnlyBad.isRecording && System.currentTimeMillis() < dl1) {
            Thread.sleep(20L)
        }
        assertEquals("Standalone recorder MUST NEVER request fabricated /ab.ts", 0, abRequests.get())
        val onlyBadState = recOnlyBad.state.value
        assertTrue("Expected Failed state when no valid segment can resolve, got $onlyBadState", onlyBadState is RecordingState.Failed)
        assertTrue((onlyBadState as RecordingState.Failed).reason.contains("#EXT-X-DEFINE"))

        val mixedEndList = """
            #EXTM3U
            #EXT-X-VERSION:8
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:39
            #EXT-X-DEFINE:QUERYPARAM="clip"
            #EXTINF:2.0,
            seg39.ts
            #EXTINF:2.0,
            {${'$'}clip}.ts
            #EXT-X-ENDLIST
        """.trimIndent()
        val callFactoryMixed = fakeCallFactory { req ->
            when (req.url.encodedPath) {
                "/live.m3u8" -> textResponse(req, mixedEndList)
                "/seg39.ts" -> binaryResponse(req, "SEG39|".toByteArray())
                "/ab.ts" -> {
                    abRequests.incrementAndGet()
                    binaryResponse(req, "FABRICATED_AB".toByteArray())
                }
                else -> errorResponse(req, 404)
            }
        }
        var mixedFile: File? = null
        val recMixed = LiveStreamRecorder(callFactoryMixed, createTempSinkFactory { mixedFile = it })
        recMixed.startRecording(room = room, stream = stream)
        val dl2 = System.currentTimeMillis() + 5_000L
        while (recMixed.isRecording && System.currentTimeMillis() < dl2) {
            Thread.sleep(20L)
        }
        assertEquals("Standalone recorder MUST NEVER request fabricated /ab.ts", 0, abRequests.get())
        val mixedState = recMixed.state.value as? RecordingState.Saved
        assertNotNull("Mixed playlist should save valid seg39 with partial warning, got ${recMixed.state.value}", mixedState)
        assertEquals("SEG39|", mixedFile!!.readText())
        assertTrue("Mixed playlist with illegal QUERYPARAM MUST set isPartial == true", mixedState!!.isPartial)
        assertTrue(mixedState.warning.orEmpty().contains("#EXT-X-DEFINE"))
    }

    @Test
    fun round18ExtXSkipDeltaPlaylistMergesSequenceInitMapByteRangeAndChainedUpdates() {
        val baseUrl = "https://cdn.example/llhls/index.m3u8"
        val fullPlaylistText = """
            #EXTM3U
            #EXT-X-VERSION:9
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:40
            #EXT-X-MAP:URI="init1.mp4",BYTERANGE="512@0"
            #EXTINF:2.0,
            #EXT-X-BYTERANGE:100@512
            media.m4s
        """.trimIndent()
        val fullParsed = HlsPlaylistParser.parse(fullPlaylistText, baseUrl) as HlsPlaylistParser.HlsParsedPlaylist.Media
        assertEquals(0L, fullParsed.skippedSegments)
        assertFalse(fullParsed.hasUnverifiedDeltaSkip)
        assertEquals(1, fullParsed.segments.size)
        assertEquals(40L, fullParsed.segments[0].sequenceNumber)
        assertEquals("https://cdn.example/llhls/init1.mp4", fullParsed.segments[0].initMap?.url)
        assertEquals(HlsPlaylistParser.HlsByteRange(length = 100L, offset = 512L), fullParsed.segments[0].byteRange)

        // 1. Delta update skipping #40 -> #41 inherits sequenceNumber=41, initMap=init1.mp4, implicit byteRange=200@612
        val delta1Text = """
            #EXTM3U
            #EXT-X-VERSION:9
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:40
            #EXT-X-SKIP:SKIPPED-SEGMENTS=1
            #EXTINF:2.0,
            #EXT-X-BYTERANGE:200
            media.m4s
        """.trimIndent()
        val delta1 = HlsPlaylistParser.parse(
            playlistText = delta1Text,
            baseUrl = "$baseUrl?_HLS_skip=YES",
            previousMediaPlaylist = fullParsed
        ) as HlsPlaylistParser.HlsParsedPlaylist.Media
        assertEquals(1L, delta1.skippedSegments)
        assertFalse("Delta with #40 in previousMediaPlaylist MUST be verified", delta1.hasUnverifiedDeltaSkip)
        assertEquals(1, delta1.segments.size)
        assertEquals(41L, delta1.segments[0].sequenceNumber)
        assertEquals("https://cdn.example/llhls/init1.mp4", delta1.segments[0].initMap?.url)
        assertEquals(HlsPlaylistParser.HlsByteRange(length = 200L, offset = 612L), delta1.segments[0].byteRange)

        // 2. Chained delta update SKIP=2 -> #42 inherits from #41, and repeated SKIP=2 with LL-HLS PART inherits cleanly!
        val delta2Text = """
            #EXTM3U
            #EXT-X-VERSION:9
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:40
            #EXT-X-SKIP:SKIPPED-SEGMENTS=2
            #EXTINF:2.0,
            #EXT-X-BYTERANGE:300
            media.m4s
        """.trimIndent()
        val delta2 = HlsPlaylistParser.parse(
            playlistText = delta2Text,
            baseUrl = "$baseUrl?_HLS_skip=YES",
            previousMediaPlaylist = delta1
        ) as HlsPlaylistParser.HlsParsedPlaylist.Media
        assertEquals(2L, delta2.skippedSegments)
        assertFalse("Chained delta SKIP=1 -> SKIP=2 MUST be verified", delta2.hasUnverifiedDeltaSkip)
        assertEquals(42L, delta2.segments.single().sequenceNumber)
        assertEquals("https://cdn.example/llhls/init1.mp4", delta2.segments.single().initMap?.url)
        assertEquals(HlsPlaylistParser.HlsByteRange(length = 300L, offset = 812L), delta2.segments.single().byteRange)

        val delta2RepeatWithPartText = """
            #EXTM3U
            #EXT-X-VERSION:9
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:40
            #EXT-X-SKIP:SKIPPED-SEGMENTS=2
            #EXTINF:2.0,
            #EXT-X-BYTERANGE:300
            media.m4s
            #EXT-X-PART:DURATION=0.5,URI="part43_0.m4s"
        """.trimIndent()
        val delta2Repeat = HlsPlaylistParser.parse(
            playlistText = delta2RepeatWithPartText,
            baseUrl = "$baseUrl?_HLS_skip=YES",
            previousMediaPlaylist = delta2
        ) as HlsPlaylistParser.HlsParsedPlaylist.Media
        assertFalse("Repeated SKIP=2 MUST find #41 in priorSkippedSegments", delta2Repeat.hasUnverifiedDeltaSkip)
        assertEquals(42L, delta2Repeat.segments.single().sequenceNumber)
        assertEquals(43L, delta2Repeat.partSegments.single().parentSequenceNumber)
        assertEquals("https://cdn.example/llhls/init1.mp4", delta2Repeat.partSegments.single().initMap?.url)

        // 3. Explicit #EXT-X-MAP after #EXT-X-SKIP overrides inherited initMap
        val deltaOverrideMapText = """
            #EXTM3U
            #EXT-X-VERSION:9
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:40
            #EXT-X-SKIP:SKIPPED-SEGMENTS=1
            #EXT-X-MAP:URI="init2.mp4"
            #EXTINF:2.0,
            seg41.m4s
        """.trimIndent()
        val deltaOverride = HlsPlaylistParser.parse(
            playlistText = deltaOverrideMapText,
            baseUrl = baseUrl,
            previousMediaPlaylist = fullParsed
        ) as HlsPlaylistParser.HlsParsedPlaylist.Media
        assertFalse(deltaOverride.hasUnverifiedDeltaSkip)
        assertEquals(41L, deltaOverride.segments.single().sequenceNumber)
        assertEquals("https://cdn.example/llhls/init2.mp4", deltaOverride.segments.single().initMap?.url)

        // 4. Delta WITHOUT previousMediaPlaylist -> hasUnverifiedDeltaSkip == true, sequence still advances to 41!
        val unverifiedNoHistory = HlsPlaylistParser.parse(delta1Text, baseUrl) as HlsPlaylistParser.HlsParsedPlaylist.Media
        assertTrue("Missing previousMediaPlaylist MUST set hasUnverifiedDeltaSkip == true", unverifiedNoHistory.hasUnverifiedDeltaSkip)
        assertEquals(1L, unverifiedNoHistory.skippedSegments)
        assertEquals(41L, unverifiedNoHistory.segments.single().sequenceNumber)

        // 5. Malformed / negative / misplaced / duplicate #EXT-X-SKIP -> hasUnverifiedDeltaSkip == true
        val badSkipPlaylists = listOf(
            "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:40\n#EXT-X-SKIP:SKIPPED-SEGMENTS=-1\n#EXTINF:2.0,\nseg41.ts",
            "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:40\n#EXT-X-SKIP:\n#EXTINF:2.0,\nseg41.ts",
            "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:40\n#EXTINF:2.0,\nseg40.ts\n#EXT-X-SKIP:SKIPPED-SEGMENTS=1\n#EXTINF:2.0,\nseg41.ts",
            "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:40\n#EXT-X-SKIP:SKIPPED-SEGMENTS=1\n#EXT-X-SKIP:SKIPPED-SEGMENTS=1\n#EXTINF:2.0,\nseg42.ts"
        )
        for (bad in badSkipPlaylists) {
            val parsedBad = HlsPlaylistParser.parse(bad, baseUrl, previousMediaPlaylist = fullParsed) as HlsPlaylistParser.HlsParsedPlaylist.Media
            assertTrue("Malformed/misplaced #EXT-X-SKIP MUST set hasUnverifiedDeltaSkip == true", parsedBad.hasUnverifiedDeltaSkip)
        }

        // 6. Standalone recorder: strips _HLS_skip, retries full URL once on unverified delta, and fails if still unverified
        assertEquals(
            "https://cdn.example/live.m3u8?tok=a+b",
            HlsPlaylistParser.stripHlsSkipQueryParam("https://cdn.example/live.m3u8?tok=a+b&_HLS_skip=YES")
        )
        val requestedUrls = java.util.concurrent.CopyOnWriteArrayList<String>()
        val pollCount = java.util.concurrent.atomic.AtomicInteger(0)
        val deltaOnlyEndList = """
            #EXTM3U
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:40
            #EXT-X-SKIP:SKIPPED-SEGMENTS=1
            #EXTINF:2.0,
            seg41.ts
            #EXT-X-ENDLIST
        """.trimIndent()
        val fullEndList = """
            #EXTM3U
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:40
            #EXTINF:2.0,
            seg40.ts
            #EXTINF:2.0,
            seg41.ts
            #EXT-X-ENDLIST
        """.trimIndent()

        // Subcase A: initial stream URL has _HLS_skip=YES -> stripped before request; first hit returns unverified delta,
        // fallback fetch returns full playlist -> saves BOTH #40 and #41 cleanly!
        val fallbackFactory = fakeCallFactory { req ->
            requestedUrls.add(req.url.toString())
            when (req.url.encodedPath) {
                "/delta-fallback/index.m3u8" -> {
                    if (pollCount.incrementAndGet() == 1) {
                        textResponse(req, deltaOnlyEndList)
                    } else {
                        textResponse(req, fullEndList)
                    }
                }
                "/delta-fallback/seg40.ts" -> binaryResponse(req, "SEG40|".toByteArray())
                "/delta-fallback/seg41.ts" -> binaryResponse(req, "SEG41|".toByteArray())
                else -> errorResponse(req, 404)
            }
        }
        val room = LiveRoom(
            platform = Platform.TWITCH,
            roomId = "skip_standalone",
            title = "Skip Standalone",
            streamerName = "Tester",
            status = LiveStatus.LIVE
        )
        val q = StreamQuality("720p", "720p")
        val l = StreamLine("primary", "Primary")
        val streamWithSkip = PlayableStream(
            platform = Platform.TWITCH,
            roomId = "skip_standalone",
            realRoomId = "skip_standalone",
            qualities = listOf(q),
            lines = listOf(l),
            currentQuality = q,
            currentLine = l,
            url = "https://cdn.example/delta-fallback/index.m3u8?_HLS_skip=YES&tok=a+b",
            format = StreamFormat.HLS
        )
        var recoveredFile: File? = null
        val recRecovered = LiveStreamRecorder(fallbackFactory, createTempSinkFactory { recoveredFile = it })
        recRecovered.startRecording(room, streamWithSkip)
        val dl1 = System.currentTimeMillis() + 5_000L
        while (recRecovered.isRecording && System.currentTimeMillis() < dl1) Thread.sleep(20L)
        assertTrue(
            "Standalone polling MUST NEVER request _HLS_skip=YES (saw $requestedUrls)",
            requestedUrls.none { it.contains("_HLS_skip", ignoreCase = true) }
        )
        val savedRecovered = recRecovered.state.value as? RecordingState.Saved
        assertNotNull("Fallback full playlist fetch should save cleanly, got ${recRecovered.state.value}", savedRecovered)
        assertFalse(savedRecovered!!.isPartial)
        assertNull(savedRecovered.warning)
        assertEquals("SEG40|SEG41|", recoveredFile!!.readText())

        // Subcase B: server always returns unverified delta playlist -> fails explicitly, never downloads seg41
        val seg41Hits = java.util.concurrent.atomic.AtomicInteger(0)
        val alwaysDeltaFactory = fakeCallFactory { req ->
            when (req.url.encodedPath) {
                "/delta-always/index.m3u8" -> textResponse(req, deltaOnlyEndList)
                "/delta-always/seg41.ts" -> {
                    seg41Hits.incrementAndGet()
                    binaryResponse(req, "UNVERIFIED_41|".toByteArray())
                }
                else -> errorResponse(req, 404)
            }
        }
        val recAlwaysDelta = LiveStreamRecorder(alwaysDeltaFactory, createTempSinkFactory {})
        recAlwaysDelta.startRecording(
            room,
            streamWithSkip.copy(url = "https://cdn.example/delta-always/index.m3u8")
        )
        val dl2 = System.currentTimeMillis() + 5_000L
        while (recAlwaysDelta.isRecording && System.currentTimeMillis() < dl2) Thread.sleep(20L)
        assertEquals("Standalone recorder MUST NOT download segments from unverified delta playlist", 0, seg41Hits.get())
        val failedState = recAlwaysDelta.state.value as? RecordingState.Failed
        assertNotNull("Persistent unverified delta MUST fail explicitly, got ${recAlwaysDelta.state.value}", failedState)
        assertTrue(failedState!!.reason.contains("#EXT-X-SKIP"))
    }

    @Test
    fun round18UnresolvedExtXMapMarksSegmentsAndPartsAndBlocksBareMediaInStandaloneRecorder() {
        val playlistText = """
            #EXTM3U
            #EXT-X-VERSION:9
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:40
            #EXT-X-MAP:URI="{${'$'}missing}.mp4"
            #EXT-X-PART:DURATION=0.5,URI="part40_0.m4s"
            #EXTINF:2.0,
            segment40.m4s
            #EXT-X-MAP:URI="init2.mp4"
            #EXTINF:2.0,
            segment41.m4s
        """.trimIndent()
        val parsed = HlsPlaylistParser.parse(playlistText, "https://cdn.example/fmp4/live.m3u8") as HlsPlaylistParser.HlsParsedPlaylist.Media
        assertTrue(parsed.hasUnresolvedVariables)
        assertTrue(parsed.hasUnresolvedInitMap)
        assertTrue(parsed.hasInitMap)
        assertEquals(2, parsed.segments.size)
        assertTrue("segment40 MUST have hasUnresolvedInitMap == true", parsed.segments[0].hasUnresolvedInitMap)
        assertNull("segment40 MUST have initMap == null", parsed.segments[0].initMap)
        assertTrue("part40_0 MUST have hasUnresolvedInitMap == true", parsed.partSegments.single().hasUnresolvedInitMap)
        assertFalse("Later valid #EXT-X-MAP MUST clear hasUnresolvedInitMap for segment41", parsed.segments[1].hasUnresolvedInitMap)
        assertEquals("https://cdn.example/fmp4/init2.mp4", parsed.segments[1].initMap?.url)

        // Standalone recorder: ONLY unresolved #EXT-X-MAP + segment40.m4s -> NEVER fetches bare segment40.m4s, returns Failed!
        val seg40Requests = java.util.concurrent.atomic.AtomicInteger(0)
        val onlyUnresolvedMapText = """
            #EXTM3U
            #EXT-X-VERSION:8
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:40
            #EXT-X-MAP:URI="{${'$'}missing}.mp4"
            #EXTINF:2.0,
            segment40.m4s
            #EXT-X-ENDLIST
        """.trimIndent()
        val callFactoryOnlyBad = fakeCallFactory { req ->
            when (req.url.encodedPath) {
                "/fmp4/live.m3u8" -> textResponse(req, onlyUnresolvedMapText)
                "/fmp4/segment40.m4s" -> {
                    seg40Requests.incrementAndGet()
                    binaryResponse(req, "BARE_M4S_BYTES".toByteArray())
                }
                else -> errorResponse(req, 404)
            }
        }
        val room = LiveRoom(
            platform = Platform.TWITCH,
            roomId = "unresolved_map_standalone",
            title = "Unresolved Map Standalone",
            streamerName = "Tester",
            status = LiveStatus.LIVE
        )
        val q = StreamQuality("1080p", "1080p")
        val l = StreamLine("primary", "Primary")
        val stream = PlayableStream(
            platform = Platform.TWITCH,
            roomId = "unresolved_map_standalone",
            realRoomId = "unresolved_map_standalone",
            qualities = listOf(q),
            lines = listOf(l),
            currentQuality = q,
            currentLine = l,
            url = "https://cdn.example/fmp4/live.m3u8",
            format = StreamFormat.HLS
        )
        val rec = LiveStreamRecorder(callFactoryOnlyBad, createTempSinkFactory {})
        rec.startRecording(room, stream)
        val dl = System.currentTimeMillis() + 5_000L
        while (rec.isRecording && System.currentTimeMillis() < dl) Thread.sleep(20L)
        assertEquals("Standalone recorder MUST NEVER fetch bare segment40.m4s under unresolved #EXT-X-MAP", 0, seg40Requests.get())
        assertTrue("Expected Failed state for unresolved #EXT-X-MAP only playlist, got ${rec.state.value}", rec.state.value is RecordingState.Failed)
    }

    @Test
    fun round18ExtXDefineChainedValueExpansionAndMedia3QueryParamCompat() {
        // 1. Chained NAME/VALUE expansion (Media3 1.11.1 HlsPlaylistParser.java:945 parity)
        val chainedPlaylist = """
            #EXTM3U
            #EXT-X-VERSION:8
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:42
            #EXT-X-DEFINE:NAME="prefix",VALUE="file"
            #EXT-X-DEFINE:NAME="clip",VALUE="{${'$'}prefix}42"
            #EXTINF:2.0,
            {${'$'}clip}.ts
        """.trimIndent()
        val chainedParsed = HlsPlaylistParser.parse(
            playlistText = chainedPlaylist,
            baseUrl = "https://cdn.example/live.m3u8"
        ) as HlsPlaylistParser.HlsParsedPlaylist.Media
        assertFalse("Chained NAME/VALUE MUST resolve cleanly", chainedParsed.hasUnresolvedVariables)
        assertTrue(chainedParsed.usesDefineVariables)
        assertEquals("https://cdn.example/file42.ts", chainedParsed.segments.single().url)
        assertNull(chainedParsed.segments.single().media3CompatUrl)

        // 2. Unresolved chained VALUE="{$undef}42" -> hasUnresolvedVariables == true and segment skipped
        val badChainedPlaylist = """
            #EXTM3U
            #EXT-X-VERSION:8
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:42
            #EXT-X-DEFINE:NAME="clip",VALUE="{${'$'}undef}42"
            #EXTINF:2.0,
            {${'$'}clip}.ts
        """.trimIndent()
        val badChainedParsed = HlsPlaylistParser.parse(
            playlistText = badChainedPlaylist,
            baseUrl = "https://cdn.example/live.m3u8"
        ) as HlsPlaylistParser.HlsParsedPlaylist.Media
        assertTrue("Unresolved chained VALUE MUST set hasUnresolvedVariables == true", badChainedParsed.hasUnresolvedVariables)
        assertTrue("Segment depending on unresolved chained VALUE MUST NOT be registered", badChainedParsed.segments.isEmpty())

        // 3. QUERYPARAM ?clip=a+b + chained NAME/VALUE -> canonical a+b_42.ts AND Media3 compat a%20b_42.ts
        val queryPlusChained = """
            #EXTM3U
            #EXT-X-VERSION:8
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:42
            #EXT-X-DEFINE:QUERYPARAM="clip"
            #EXT-X-DEFINE:NAME="seg",VALUE="{${'$'}clip}_42"
            #EXTINF:2.0,
            {${'$'}seg}.ts
        """.trimIndent()
        val queryPlusParsed = HlsPlaylistParser.parse(
            playlistText = queryPlusChained,
            baseUrl = "https://cdn.example/live.m3u8?clip=a+b"
        ) as HlsPlaylistParser.HlsParsedPlaylist.Media
        assertFalse(queryPlusParsed.hasUnresolvedVariables)
        assertEquals("https://cdn.example/a+b_42.ts", queryPlusParsed.segments.single().url)
        assertEquals("https://cdn.example/a%20b_42.ts", queryPlusParsed.segments.single().media3CompatUrl)

        // 4. Master QUERYPARAM ?dir=x+y -> Media IMPORT="dir" -> canonical x+y/seg42.ts AND Media3 compat x%20y/seg42.ts
        val masterText = """
            #EXTM3U
            #EXT-X-VERSION:8
            #EXT-X-DEFINE:QUERYPARAM="dir"
            #EXT-X-STREAM-INF:BANDWIDTH=4000000
            {${'$'}dir}/media.m3u8
        """.trimIndent()
        val masterParsed = HlsPlaylistParser.parse(
            playlistText = masterText,
            baseUrl = "https://cdn.example/master.m3u8?dir=x+y"
        ) as HlsPlaylistParser.HlsParsedPlaylist.Master
        assertEquals("https://cdn.example/x+y/media.m3u8", masterParsed.variants.single().url)
        assertEquals("https://cdn.example/x%20y/media.m3u8", masterParsed.variants.single().media3CompatUrl)
        assertEquals("x+y", masterParsed.definedVariables["dir"])
        assertEquals("x y", masterParsed.media3DefinedVariables["dir"])

        val mediaImportText = """
            #EXTM3U
            #EXT-X-VERSION:8
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:42
            #EXT-X-DEFINE:IMPORT="dir"
            #EXTINF:2.0,
            /{${'$'}dir}/seg42.ts
        """.trimIndent()
        val mediaImportParsed = HlsPlaylistParser.parse(
            playlistText = mediaImportText,
            baseUrl = "https://cdn.example/x+y/media.m3u8",
            inheritedVariables = masterParsed.definedVariables,
            inheritedMedia3Variables = masterParsed.media3DefinedVariables
        ) as HlsPlaylistParser.HlsParsedPlaylist.Media
        assertEquals("https://cdn.example/x+y/seg42.ts", mediaImportParsed.segments.single().url)
        assertEquals("https://cdn.example/x%20y/seg42.ts", mediaImportParsed.segments.single().media3CompatUrl)
    }

    @Test
    fun round19ExtXSkipVerifiesEntireContiguousSkippedRange() {
        val baseUrl = "https://cdn.example/skip-range/live.m3u8"

        // 1. Exact Codex Round 18 P2-3 Repro:
        //    Previous snapshot contains ONLY segment #40 (missing #39!).
        //    Delta playlist has MEDIA-SEQUENCE:39, SKIPPED-SEGMENTS=2, followed by #41.
        //    MUST set hasUnverifiedDeltaSkip == true, clear priorSkippedSegments, and NOT inherit initMap/byteRange!
        val prevOnly40Text = """
            #EXTM3U
            #EXT-X-VERSION:9
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:40
            #EXT-X-MAP:URI="init40.mp4"
            #EXTINF:2.0,
            #EXT-X-BYTERANGE:100@200
            media.m4s
        """.trimIndent()
        val prevOnly40 = HlsPlaylistParser.parse(prevOnly40Text, baseUrl) as HlsPlaylistParser.HlsParsedPlaylist.Media
        assertFalse(prevOnly40.hasUnverifiedDeltaSkip)
        assertEquals(listOf(40L), prevOnly40.segments.map { it.sequenceNumber })

        val deltaSkip2From39Text = """
            #EXTM3U
            #EXT-X-VERSION:9
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:39
            #EXT-X-SKIP:SKIPPED-SEGMENTS=2
            #EXTINF:2.0,
            #EXT-X-BYTERANGE:150
            media.m4s
        """.trimIndent()
        val unverifiedMissing39 = HlsPlaylistParser.parse(
            playlistText = deltaSkip2From39Text,
            baseUrl = "$baseUrl?_HLS_skip=YES",
            previousMediaPlaylist = prevOnly40
        ) as HlsPlaylistParser.HlsParsedPlaylist.Media
        assertTrue(
            "Delta SKIPPED-SEGMENTS=2 at MEDIA-SEQUENCE:39 MUST be unverified when #39 is absent from previous snapshot",
            unverifiedMissing39.hasUnverifiedDeltaSkip
        )
        assertTrue(
            "Unverified delta MUST NOT populate partial priorSkippedSegments",
            unverifiedMissing39.priorSkippedSegments.isEmpty()
        )
        assertEquals(41L, unverifiedMissing39.segments.single().sequenceNumber)
        assertNull(
            "Unverified delta MUST NOT inherit initMap from incomplete skipped history",
            unverifiedMissing39.segments.single().initMap
        )
        assertTrue(
            "Unverified delta MUST NOT inherit implicit byteRange cursor from incomplete skipped history",
            unverifiedMissing39.segments.single().hasInvalidByteRange
        )

        // 2. Positive control: previous snapshot contains contiguous [39, 40] -> VERIFIED!
        val prev39And40Text = """
            #EXTM3U
            #EXT-X-VERSION:9
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:39
            #EXT-X-MAP:URI="init39.mp4"
            #EXTINF:2.0,
            #EXT-X-BYTERANGE:100@100
            media.m4s
            #EXT-X-MAP:URI="init40.mp4"
            #EXTINF:2.0,
            #EXT-X-BYTERANGE:100@200
            media.m4s
        """.trimIndent()
        val prev39And40 = HlsPlaylistParser.parse(prev39And40Text, baseUrl) as HlsPlaylistParser.HlsParsedPlaylist.Media
        val verifiedSkip2 = HlsPlaylistParser.parse(
            playlistText = deltaSkip2From39Text,
            baseUrl = "$baseUrl?_HLS_skip=YES",
            previousMediaPlaylist = prev39And40
        ) as HlsPlaylistParser.HlsParsedPlaylist.Media
        assertFalse(
            "Delta SKIPPED-SEGMENTS=2 at MEDIA-SEQUENCE:39 MUST verify when full [39, 40] range is present",
            verifiedSkip2.hasUnverifiedDeltaSkip
        )
        assertEquals(listOf(39L, 40L), verifiedSkip2.priorSkippedSegments.map { it.sequenceNumber })
        assertEquals(41L, verifiedSkip2.segments.single().sequenceNumber)
        assertEquals("https://cdn.example/skip-range/init40.mp4", verifiedSkip2.segments.single().initMap?.url)
        assertEquals(
            HlsPlaylistParser.HlsByteRange(length = 150L, offset = 300L),
            verifiedSkip2.segments.single().byteRange
        )

        // 3. Internal gap control: previous snapshot has [38, 40] (missing #39 due to unresolved variable) -> UNVERIFIED!
        val prevWithGapAt39Text = """
            #EXTM3U
            #EXT-X-VERSION:9
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:38
            #EXT-X-MAP:URI="init38.mp4"
            #EXTINF:2.0,
            seg38.m4s
            #EXTINF:2.0,
            {${'$'}missing39}.m4s
            #EXTINF:2.0,
            seg40.m4s
        """.trimIndent()
        val prevWithGapAt39 = HlsPlaylistParser.parse(prevWithGapAt39Text, baseUrl) as HlsPlaylistParser.HlsParsedPlaylist.Media
        assertEquals(listOf(38L, 40L), prevWithGapAt39.segments.map { it.sequenceNumber })

        val deltaSkip3From38Text = """
            #EXTM3U
            #EXT-X-VERSION:9
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:38
            #EXT-X-SKIP:SKIPPED-SEGMENTS=3
            #EXTINF:2.0,
            seg41.m4s
        """.trimIndent()
        val unverifiedGap39 = HlsPlaylistParser.parse(
            playlistText = deltaSkip3From38Text,
            baseUrl = "$baseUrl?_HLS_skip=YES",
            previousMediaPlaylist = prevWithGapAt39
        ) as HlsPlaylistParser.HlsParsedPlaylist.Media
        assertTrue(
            "Delta SKIPPED-SEGMENTS=3 at MEDIA-SEQUENCE:38 MUST be unverified when #39 is missing between #38 and #40",
            unverifiedGap39.hasUnverifiedDeltaSkip
        )
        assertTrue(unverifiedGap39.priorSkippedSegments.isEmpty())
        assertNull(unverifiedGap39.segments.single().initMap)

        // 4. Capacity guard: SKIPPED-SEGMENTS > MAX_PRIOR_SKIPPED_HISTORY (256) MUST be marked unverified
        val hugeSkipText = """
            #EXTM3U
            #EXT-X-VERSION:9
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:1
            #EXT-X-SKIP:SKIPPED-SEGMENTS=257
            #EXTINF:2.0,
            seg258.m4s
        """.trimIndent()
        val unverifiedHugeSkip = HlsPlaylistParser.parse(
            playlistText = hugeSkipText,
            baseUrl = "$baseUrl?_HLS_skip=YES",
            previousMediaPlaylist = prev39And40
        ) as HlsPlaylistParser.HlsParsedPlaylist.Media
        assertTrue(unverifiedHugeSkip.hasUnverifiedDeltaSkip)
        assertTrue(unverifiedHugeSkip.priorSkippedSegments.isEmpty())
        assertEquals(258L, unverifiedHugeSkip.segments.single().sequenceNumber)
    }

    @Test
    fun `Round20 Finding1_7 P1-1 parseMaster expands GROUP-ID AUDIO audioGroupHasMuxed and external audio URIs separately for Media3 vs RFC`() {
        val masterUrl = "https://cdn.example/live/master.m3u8?grp=a+b"
        val masterText = """
            #EXTM3U
            #EXT-X-VERSION:8
            #EXT-X-DEFINE:QUERYPARAM="grp"
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="{${'$'}grp}",NAME="External",URI="ext-audio.m3u8"
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="a+b",NAME="Muxed"
            #EXT-X-STREAM-INF:BANDWIDTH=6000000,RESOLUTION=1920x1080,CODECS="avc1.64002a,mp4a.40.2",AUDIO="{${'$'}grp}"
            video-a.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=3000000,RESOLUTION=1280x720,CODECS="avc1.4d401f,mp4a.40.2",AUDIO="a+b"
            video-c.m3u8
        """.trimIndent()

        val parsed = HlsPlaylistParser.parse(masterText, masterUrl) as HlsPlaylistParser.HlsParsedPlaylist.Master
        assertEquals(2, parsed.variants.size)
        val variantA = parsed.variants[0]
        val variantC = parsed.variants[1]

        // RFC vs Media3 AUDIO group IDs MUST remain strictly separate
        assertEquals("a+b", variantA.audioGroupId)
        assertEquals("a b", variantA.media3AudioGroupId)
        assertEquals("a+b", variantC.audioGroupId)
        assertNull(variantC.media3AudioGroupId)

        // Separate muxed and external-audio maps for Media3 vs RFC
        assertEquals(mapOf("a+b" to true), parsed.media3AudioGroupHasMuxedRendition)
        assertEquals(mapOf("a+b" to true), parsed.rfcAudioGroupHasMuxedRendition)
        assertEquals(
            mapOf("a b" to setOf("https://cdn.example/live/ext-audio.m3u8")),
            parsed.media3AudioGroupExternalUrls
        )
        assertEquals(
            mapOf("a+b" to setOf("https://cdn.example/live/ext-audio.m3u8")),
            parsed.rfcAudioGroupExternalUrls
        )

        // Under Media3: Variant A ("a b") is external-only demuxed; Variant C ("a+b") is muxed!
        assertTrue(
            "Variant A (AUDIO={\$grp} -> Media3 group 'a b') MUST be classified as external demuxed audio",
            parsed.hasMedia3ExternalDemuxedAudioFor(variantA)
        )
        assertFalse(
            "Variant C (AUDIO='a+b') MUST remain muxed under Media3",
            parsed.hasMedia3ExternalDemuxedAudioFor(variantC)
        )
        assertEquals(
            setOf("https://cdn.example/live/ext-audio.m3u8"),
            parsed.media3ExternalAudioUrlsFor(variantA)
        )
        assertTrue(
            "Variant C ('a+b') has NO Media3 external audio URLs",
            parsed.media3ExternalAudioUrlsFor(variantC).isEmpty()
        )

        // Under RFC: both Variant A and Variant C map to mixed group "a+b" (which has muxed rendition)
        assertFalse(parsed.hasRfcExternalDemuxedAudioFor(variantA))
        assertFalse(parsed.hasRfcExternalDemuxedAudioFor(variantC))
        assertEquals(
            setOf("https://cdn.example/live/ext-audio.m3u8"),
            parsed.rfcExternalAudioUrlsFor(variantA)
        )
        assertEquals(
            setOf("https://cdn.example/live/ext-audio.m3u8"),
            parsed.rfcExternalAudioUrlsFor(variantC)
        )

        // Control: when EXT-X-MEDIA URI ALSO expands {$grp}, Media3 vs RFC resolve separate audio URLs under their own groups
        val masterWithTemplateUri = """
            #EXTM3U
            #EXT-X-VERSION:8
            #EXT-X-DEFINE:QUERYPARAM="grp"
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="{${'$'}grp}",NAME="External",URI="{${'$'}grp}/ext-audio.m3u8"
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="a+b",NAME="Muxed"
            #EXT-X-STREAM-INF:BANDWIDTH=6000000,RESOLUTION=1920x1080,CODECS="avc1.64002a,mp4a.40.2",AUDIO="{${'$'}grp}"
            video-a.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=3000000,RESOLUTION=1280x720,CODECS="avc1.4d401f,mp4a.40.2",AUDIO="a+b"
            video-c.m3u8
        """.trimIndent()
        val parsedTemplated = HlsPlaylistParser.parse(masterWithTemplateUri, masterUrl) as HlsPlaylistParser.HlsParsedPlaylist.Master
        val templatedA = parsedTemplated.variants[0]
        val templatedC = parsedTemplated.variants[1]
        assertTrue(parsedTemplated.hasMedia3ExternalDemuxedAudioFor(templatedA))
        assertFalse(parsedTemplated.hasMedia3ExternalDemuxedAudioFor(templatedC))
        assertEquals(
            setOf("https://cdn.example/live/a%20b/ext-audio.m3u8"),
            parsedTemplated.media3ExternalAudioUrlsFor(templatedA)
        )
        assertEquals(
            setOf("https://cdn.example/live/a+b/ext-audio.m3u8"),
            parsedTemplated.rfcExternalAudioUrlsFor(templatedA)
        )
    }

    @Test
    fun `Round21 Finding1_7 P1-1 parseMaster preserves exact whitespace in quoted GROUP-ID and AUDIO for literal and queryparam groups`() {
        // 1. parseAttributeList preserves leading, interior, and trailing spaces verbatim in quoted strings
        val attrs = HlsPlaylistParser.parseAttributeList(
            """TYPE=AUDIO,GROUP-ID="voice ",NAME=" External ",AUDIO=" voice ",URI="ext.m3u8""""
        )
        assertEquals("voice ", attrs["GROUP-ID"])
        assertEquals(" External ", attrs["NAME"])
        assertEquals(" voice ", attrs["AUDIO"])

        // 2. Codex Round 20 Repro A: literal GROUP-ID="voice " (external-only) vs GROUP-ID="voice" (muxed)
        val masterLiteralSpace = """
            #EXTM3U
            #EXT-X-VERSION:8
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="voice ",NAME="External",URI="ext.m3u8"
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="voice",NAME="Muxed"
            #EXT-X-STREAM-INF:BANDWIDTH=6000000,RESOLUTION=1920x1080,CODECS="avc1.64002a,mp4a.40.2",AUDIO="voice "
            video-a.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=3000000,RESOLUTION=1280x720,CODECS="avc1.4d401f,mp4a.40.2",AUDIO="voice"
            video-c.m3u8
        """.trimIndent()
        val parsedA = HlsPlaylistParser.parse(
            masterLiteralSpace,
            "https://cdn.example/live/master.m3u8"
        ) as HlsPlaylistParser.HlsParsedPlaylist.Master
        val varA = parsedA.variants[0]
        val varC = parsedA.variants[1]
        assertEquals("voice ", varA.audioGroupId)
        assertEquals("voice", varC.audioGroupId)
        assertTrue(
            "Variant A (AUDIO=\"voice \") MUST be external-only demuxed under RFC",
            parsedA.hasRfcExternalDemuxedAudioFor(varA)
        )
        assertTrue(
            "Variant A (AUDIO=\"voice \") MUST be external-only demuxed under Media3",
            parsedA.hasMedia3ExternalDemuxedAudioFor(varA)
        )
        assertTrue(parsedA.hasExternalDemuxedAudioFor(varA))
        assertEquals(
            setOf("https://cdn.example/live/ext.m3u8"),
            parsedA.rfcExternalAudioUrlsFor(varA)
        )
        assertEquals(
            setOf("https://cdn.example/live/ext.m3u8"),
            parsedA.media3ExternalAudioUrlsFor(varA)
        )
        assertFalse(
            "Variant C (AUDIO=\"voice\") MUST remain muxed under RFC",
            parsedA.hasRfcExternalDemuxedAudioFor(varC)
        )
        assertFalse(
            "Variant C (AUDIO=\"voice\") MUST remain muxed under Media3",
            parsedA.hasMedia3ExternalDemuxedAudioFor(varC)
        )
        assertEquals(
            "bestMuxedVariant() MUST skip AUDIO=\"voice \" and choose AUDIO=\"voice\"",
            "https://cdn.example/live/video-c.m3u8",
            parsedA.bestMuxedVariant()?.url
        )

        // 3. Codex Round 20 Repro B: ?grp=a+ expanding AUDIO="{$grp}" to "a " under Media3 vs AUDIO="a" (muxed)
        val masterTrailingPlus = """
            #EXTM3U
            #EXT-X-VERSION:8
            #EXT-X-DEFINE:QUERYPARAM="grp"
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="{${'$'}grp}",NAME="External",URI="ext.m3u8"
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="a",NAME="Muxed"
            #EXT-X-STREAM-INF:BANDWIDTH=6000000,RESOLUTION=1920x1080,CODECS="avc1.64002a,mp4a.40.2",AUDIO="{${'$'}grp}"
            video-a.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=3000000,RESOLUTION=1280x720,CODECS="avc1.4d401f,mp4a.40.2",AUDIO="a"
            video-c.m3u8
        """.trimIndent()
        val parsedB = HlsPlaylistParser.parse(
            masterTrailingPlus,
            "https://cdn.example/live/master.m3u8?grp=a+"
        ) as HlsPlaylistParser.HlsParsedPlaylist.Master
        val varB_A = parsedB.variants[0]
        val varB_C = parsedB.variants[1]
        assertEquals("a+", varB_A.audioGroupId)
        assertEquals("a ", varB_A.media3AudioGroupId)
        assertEquals("a", varB_C.audioGroupId)
        assertNull(varB_C.media3AudioGroupId)
        assertTrue(
            "Variant A (Media3 group 'a ') MUST NOT collapse into muxed group 'a'",
            parsedB.hasMedia3ExternalDemuxedAudioFor(varB_A)
        )
        assertTrue(parsedB.hasRfcExternalDemuxedAudioFor(varB_A))
        assertFalse(parsedB.hasMedia3ExternalDemuxedAudioFor(varB_C))
        assertFalse(parsedB.hasRfcExternalDemuxedAudioFor(varB_C))
        assertEquals(
            setOf("https://cdn.example/live/ext.m3u8"),
            parsedB.media3ExternalAudioUrlsFor(varB_A)
        )
        assertTrue(parsedB.media3ExternalAudioUrlsFor(varB_C).isEmpty())
        assertEquals(
            "https://cdn.example/live/video-c.m3u8",
            parsedB.bestMuxedVariant()?.url
        )
    }

    @Test
    fun `Round21 Finding1_7 P1-2 RFC externalAudioUrlsFor and bestMuxedVariant compare ONLY against RFC variant url never media3CompatUrl`() {
        val masterUrl = "https://cdn.example/live/master.m3u8?clip=a+b"
        val masterText = """
            #EXTM3U
            #EXT-X-VERSION:8
            #EXT-X-DEFINE:QUERYPARAM="clip"
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="External",URI="a%20b.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=4000000,RESOLUTION=1920x1080,CODECS="avc1.64002a,mp4a.40.2",AUDIO="aud"
            {${'$'}clip}.m3u8
        """.trimIndent()

        val parsed = HlsPlaylistParser.parse(masterText, masterUrl) as HlsPlaylistParser.HlsParsedPlaylist.Master
        val variant = parsed.variants.single()
        assertEquals("https://cdn.example/live/a+b.m3u8", variant.url)
        assertEquals("https://cdn.example/live/a%20b.m3u8", variant.media3CompatUrl)

        // Pure RFC semantics: a%20b.m3u8 != a+b.m3u8 -> required external audio MUST NOT be dropped!
        assertEquals(
            setOf("https://cdn.example/live/a%20b.m3u8"),
            parsed.rfcExternalAudioUrlsFor(variant)
        )
        assertEquals(
            setOf("https://cdn.example/live/a%20b.m3u8"),
            parsed.externalAudioUrlsFor(variant)
        )
        assertEquals(
            setOf("https://cdn.example/live/a%20b.m3u8"),
            parsed.externalAudioUrls
        )
        assertTrue(parsed.hasRfcExternalDemuxedAudioFor(variant))
        assertTrue(parsed.hasExternalDemuxedAudioFor(variant))
        assertTrue(parsed.hasExternalDemuxedAudio)
        assertNull(
            "bestMuxedVariant() MUST return null when sole variant's RFC external audio matches only media3CompatUrl",
            parsed.bestMuxedVariant()
        )

        // Media3 semantics stay independent: under Media3, primaryVariantUrl == a%20b.m3u8 == audio URI
        assertTrue(parsed.media3ExternalAudioUrlsFor(variant).isEmpty())
        assertFalse(parsed.hasMedia3ExternalDemuxedAudioFor(variant))
    }

    private fun createTempSinkFactory(onCreated: (File) -> Unit): RecordingOutputSinkFactory {
        return RecordingOutputSinkFactory { fileName, _ ->
            val file = File(tempFolder.root, fileName)
            onCreated(file)
            val fos = FileOutputStream(file)
            object : RecordingOutputSink {
                override val fileName: String = fileName
                override val uriString: String = file.toURI().toString()
                override val filePath: String = file.absolutePath
                override val outputStream: OutputStream = fos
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
    }

    private fun fakeCallFactory(handler: (Request) -> Response): Call.Factory =
        OkHttpClient.Builder()
            .addInterceptor { chain -> handler(chain.request()) }
            .build()

    private fun binaryResponse(request: Request, bytes: ByteArray): Response =
        Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body(bytes.toResponseBody("application/octet-stream".toMediaType()))
            .build()

    private fun textResponse(request: Request, text: String): Response =
        Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body(text.toResponseBody("application/vnd.apple.mpegurl".toMediaType()))
            .build()

    private fun errorResponse(request: Request, code: Int): Response =
        Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message("Error")
            .body(ByteArray(0).toResponseBody(null))
            .build()

    private fun buildSampleFlvSegment(videoKeyframeTs: Long, audioTs: Long, videoInterTs: Long): ByteArray {
        val header = ByteBuffer.allocate(13).apply {
            put('F'.code.toByte())
            put('L'.code.toByte())
            put('V'.code.toByte())
            put(1)
            put(5)
            putInt(9)
            putInt(0)
        }.array()
        return ByteArrayOutputStream().apply {
            write(header)
            write(makeRawFlvTag(FlvConstants.TAG_VIDEO, 0L, byteArrayOf(0x17, 0x00, 0x01, 0x64)))
            write(makeRawFlvTag(FlvConstants.TAG_AUDIO, 0L, byteArrayOf(0xAF.toByte(), 0x00, 0x12, 0x10)))
            write(makeVideoKeyframeTag(videoKeyframeTs, 0x11))
            write(makeAudioTag(audioTs, 0x22))
            write(makeRawFlvTag(FlvConstants.TAG_VIDEO, videoInterTs, byteArrayOf(0x27, 0x01, 0, 0, 0, 0x33)))
        }.toByteArray()
    }

    private fun makeVideoKeyframeTag(timestampMs: Long, marker: Byte): ByteArray =
        makeRawFlvTag(FlvConstants.TAG_VIDEO, timestampMs, byteArrayOf(0x17, 0x01, 0, 0, 0, marker))

    private fun makeAudioTag(timestampMs: Long, marker: Byte): ByteArray =
        makeRawFlvTag(FlvConstants.TAG_AUDIO, timestampMs, byteArrayOf(0xAF.toByte(), 0x01, marker))

    private fun makeRawFlvTag(type: Int, ts: Long, data: ByteArray): ByteArray {
        val out = ByteArray(11 + data.size + 4)
        out[0] = type.toByte()
        out[1] = ((data.size ushr 16) and 0xFF).toByte()
        out[2] = ((data.size ushr 8) and 0xFF).toByte()
        out[3] = (data.size and 0xFF).toByte()
        out[4] = ((ts ushr 16) and 0xFF).toByte()
        out[5] = ((ts ushr 8) and 0xFF).toByte()
        out[6] = (ts and 0xFF).toByte()
        out[7] = ((ts ushr 24) and 0xFF).toByte()
        System.arraycopy(data, 0, out, 11, data.size)
        val prev = 11 + data.size
        out[11 + data.size] = ((prev ushr 24) and 0xFF).toByte()
        out[11 + data.size + 1] = ((prev ushr 16) and 0xFF).toByte()
        out[11 + data.size + 2] = ((prev ushr 8) and 0xFF).toByte()
        out[11 + data.size + 3] = (prev and 0xFF).toByte()
        return out
    }
}
