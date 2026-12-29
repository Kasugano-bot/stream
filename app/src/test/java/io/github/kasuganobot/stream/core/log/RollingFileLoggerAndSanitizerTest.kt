package io.github.kasuganobot.stream.core.log

import io.github.kasuganobot.stream.core.network.NetworkClientFactory
import io.github.kasuganobot.stream.core.openDocumentOutput
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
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
import okio.ForwardingSource
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RollingFileLoggerAndSanitizerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun failedSnapshotCleansBothFilesAndStartupOnlyRemovesStaleSnapshots() {
        val directory = tempFolder.newFolder()
        val result = runCatching {
            withLogTempFile(directory, "ps_log_raw_") { raw ->
                raw.writeText("snapshot")
                withLogTempFile(directory, "ps_log_san_") { throw java.io.IOException("no space") }
            }
        }
        assertTrue(result.isFailure)
        assertTrue(directory.listFiles()!!.isEmpty())
        val old = File.createTempFile("ps_log_raw_", ".tmp", directory).apply { setLastModified(1L) }
        val active = File.createTempFile("ps_log_san_", ".tmp", directory)
        val unrelated = File.createTempFile("other", ".tmp", directory).apply { setLastModified(1L) }
        RollingFileLogger(directory).close()
        assertFalse(old.exists())
        assertTrue(active.exists())
        assertTrue(unrelated.exists())
    }

    @Test
    fun documentOutputFallsBackOnlyForUnsupportedTruncateMode() {
        val attempts = mutableListOf<String>()
        val output = ByteArrayOutputStream()
        assertSame(output, openDocumentOutput { mode ->
            attempts.add(mode)
            if (mode == "wt") throw java.io.FileNotFoundException("unsupported mode")
            output
        })
        assertEquals(listOf("wt", "w"), attempts)
        attempts.clear()
        assertTrue(runCatching {
            openDocumentOutput { mode ->
                attempts.add(mode)
                throw SecurityException("no permission")
            }
        }.isFailure)
        assertEquals(listOf("wt"), attempts)
    }

    @Test
    fun imageResizePreservesQueriesAndOnlyChangesKnownHosts() {
        val query = "?v=1&ref=@x%2Fy#fragment"
        assertEquals("https://i0.hdslb.com/a.jpg@480w.webp$query",
            NetworkClientFactory.normalizeImageUrl("//i0.hdslb.com/a.jpg$query"))
        assertEquals("https://i0.hdslb.com/a.jpg@100w.webp$query",
            NetworkClientFactory.normalizeImageUrl("//i0.hdslb.com/a.jpg@480w.webp$query", 100))
        listOf("https://nothdslb.com/a.jpg", "https://example.com/a?x=hdslb.com",
            "https://example.com/?u=https://i0.hdslb.com/a", "https://notdouyucdn.cn/dy1").forEach {
            assertEquals(it, NetworkClientFactory.normalizeImageUrl(it))
        }
    }

    @Test
    fun diskFailureKeepsMemoryLogsAndResumesOnlyAfterBackoff() {
        for (async in listOf(true, false)) {
            val failure = CountDownLatch(1)
            val clock = AtomicLong(0)
            RollingFileLogger(tempFolder.newFolder(), asyncDiskWrites = async, monotonicNanos = {
                failure.countDown()
                clock.get()
            }).use { logger ->
                // A directory in place of the file reliably fails open, even as root.
                assertTrue(logger.currentFile.mkdir())
                logger.log(LogLevel.INFO, "Test", "memory-only")
                assertTrue(failure.await(3, TimeUnit.SECONDS))
                logger.flush()
                assertEquals("memory-only", logger.entries.value.single().message)
                assertEquals(0L, logger.diskSizeBytes())
                assertTrue(logger.currentFile.delete())

                clock.set(4_999_999_999L)
                logger.logSync(LogLevel.WARN, "Test", "during-backoff")
                assertFalse(logger.currentFile.exists())
                assertEquals("during-backoff", logger.entries.value.last().message)

                clock.set(5_000_000_000L)
                logger.log(LogLevel.INFO, "Test", "recovered")
                logger.flush()
                val persisted = logger.currentFile.readText()
                assertTrue(persisted.contains("recovered"))
                assertFalse(persisted.contains("during-backoff"))
                assertEquals(logger.currentFile.length(), logger.totalSizeBytes.value)
            }
        }
    }

    @Test
    fun `device identifiers IPs search terms and CDN signing aliases never enter a shared report`() {
        val fields = listOf(
            "volcSecret", "K", "sk", "flvsk", "oi", "client_ip", "tencent_test_client_ip",
            "dispatch_from", "mid", "trid", "site", "sid_l", "user_unique_id", "internal_ext",
            "unique_id", "t_id", "cursor", "did", "sid", "u", "sdk_sid", "seqid", "q", "kw", "keyword", "query"
        )
        val source = "https://cdn.example/live.flv?" +
            fields.joinToString("&") { "$it=private%2Fvalue,second;third" } +
            "&qn=10000&codec=1 (416ms)\n" +
            "Failed to connect to cdn.example/192.0.2.31:443 from /[2001:db8::2] (port 31000)\n" +
            """{"did":456789,"query":"private\"value","safe":true}"""
        val safe = LogSanitizer.sanitize(source)
        fields.forEach { assertTrue("$it missing", safe.contains("$it=***")) }
        for (secret in listOf("private", "second", "third", "192.0.2.31", "2001:db8", "456789")) {
            assertFalse("Leaked $secret", safe.contains(secret))
        }
        assertTrue(safe.contains("qn=10000&codec=1 (416ms)"))
        assertTrue(safe.contains("cdn.example/<ip>:443"))
        assertTrue(safe.contains(""""safe":true"""))
        assertEquals(safe, LogSanitizer.sanitize(safe))
    }

    @Test
    fun `share tokens legacy filenames and client versions stay safe when exported again`() {
        val raw = listOf(
            "https://v.douyin.com/Hidden_A-1/?sec_user_id=HiddenUid&room=42",
            "https://v.kuaishou.com/HiddenKS v.kuaishou.com:HiddenShort v.douyin.com:HiddenDy",
            "https://www.kuaishou.com/f/HiddenShare?principalId=HiddenPid ks_f:Hidden2",
            "https://live.kuaishou.com/?eid=HiddenEid&ref=%3FprincipalId%3DHiddenPid%26userId%3DHiddenId",
            "target=reflow:123456789:HiddenUser secUid=HiddenAlias secUserId=HiddenOther",
            """{"sec_uid":"HiddenJson","sec_user_id":"HiddenId","count":3}""",
            "go=%3Fsec%5Fuser%5Fid%3DHiddenNested%26room%3D42 encoded=reflow%3A123%3AHiddenUser",
            "file=PureStream_huya_主播Hidden._1_20261228_190102_223344.flv bytes=245 partial=false",
            "/Movies/PureStream/PureStream_douyin_Hidden_20261228_190102.mp4 saved",
            "browser_version=125.0.0.0&engine_version=<ip>&src=192.0.2.14"
        )
        val prefix = "2026-12-28 19:01:02.001 I/Http [main]: "
        val dir = tempFolder.newFolder()
        File(dir, RollingFileLogger.PREV_FILE_NAME).writeText(raw.joinToString("") { "$prefix$it\n" })
        RollingFileLogger(dir, asyncDiskWrites = false).use { logger ->
            assertEquals(raw.size, logger.entries.value.size)
            logger.logSync(LogLevel.INFO, "Http", raw.first())
            for (text in listOf(logger.entries.value.joinToString("\n") { it.message }, logger.readCombinedLogText())) {
                assertFalse(text.contains("Hidden"))
                assertFalse(text.contains("主播"))
                assertTrue(text.contains("sec_user_id=***&room=42"))
                assertTrue(text.contains("reflow:123456789:***"))
                assertTrue(text.contains("%26room%3D42"))
                assertTrue(text.contains("PureStream_huya_***.flv bytes=245 partial=false"))
                assertTrue(text.contains("PureStream_douyin_***.mp4 saved"))
                assertTrue(text.contains("browser_version=<version>&engine_version=<version>&src=<ip>"))
                assertEquals(text, LogSanitizer.sanitize(text))
            }
            assertFalse(logger.currentFile.readText().contains("Hidden"))
        }
    }

    @Test
    fun `background hydration prepends only the bounded sanitized tail without overwriting startup events`() = runBlocking {
        val dir = tempFolder.newFolder()
        val prefix = "2026-12-15 12:00:01.001 I/Http [main]: "
        File(dir, RollingFileLogger.PREV_FILE_NAME).writeText(
            "x".repeat(300_000) + "\n" + prefix + "prior\n"
        )
        File(dir, RollingFileLogger.CURRENT_FILE_NAME).writeText(prefix + "GET https://example.com/?did=secret\n")
        RollingFileLogger(dir, ringBufferCapacity = 3, hydrateInBackground = true).use { logger ->
            logger.log(LogLevel.INFO, "AppInit", "fresh")
            val entries = withTimeout(3_000) { logger.entries.first { it.size == 3 } }
            assertEquals(listOf("prior", "GET https://example.com/?did=***", "fresh"), entries.map { it.message })
            assertEquals(3, entries.map { it.id }.distinct().size)
            logger.clear()
            assertTrue(logger.entries.value.isEmpty())
        }
    }

    @Test
    fun `previous version files are scrubbed before display export and byte trimming`() {
        val dir = tempFolder.newFolder()
        val prefix = "2026-12-15 12:00:01.001 I/Http [main]: "
        val capability = "Sensitive".repeat(120)
        File(dir, RollingFileLogger.PREV_FILE_NAME).writeText(
            "${prefix}GET https://cdn.example/s1/v1/segment/$capability.ts?dna=oldSensitiveCode\n"
        )
        File(dir, RollingFileLogger.CURRENT_FILE_NAME).writeText(
            "${prefix}GET https://cdn.example/live?volcSecret=SensitiveValue&did=SensitiveId&qn=400\n"
        )
        RollingFileLogger(dir).use { logger ->
            assertEquals(2, logger.entries.value.size)
            val export = logger.readCombinedLogText("测试", maxBytes = 320)
            for (text in listOf(logger.entries.value.joinToString(), export)) {
                assertFalse(text.contains("Sensitive"))
                assertTrue(text.contains("volcSecret=***&did=***&qn=400"))
                assertTrue(text.contains("...***.ts"))
            }
            assertTrue(export.toByteArray().size <= 320)
        }
    }

    @Test
    fun `LogSanitizer scrubs cookies, Bearer tokens, PATs, JSON fields, and partially redacts stream signatures`() {
        val rawLog = """
            Headers:
            Authorization: Bearer eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.secretPayload
            Cookie: buvid3=PUBLIC_OK; SESSDATA=9f8e7d6c%2C175000%2Cabcdef; bili_jct=csrf_secret_9988; DedeUserID=12345
            DouyuCookie: acf_uid=888; acf_auth=douyu_auth_secret_val; acf_jwt_token=douyu_jwt_xyz
            HuyaCookie: udb_biztoken=huya_biz_111; udb_cred=huya_cred_222; udb_l=huya_l_333
            X-Paste-Token: debian_secret_tok_777
            Query: X-Paste-Token=inline_paste_secret&githubToken=ghp_SuperSecretTokenValue123456789
            Json: {"githubToken": "github_pat_11AABBCCDD_VerySecretToken987654", "SESSDATA": "json_sess_val", "safeKey": "visible"}
        """.trimIndent()

        val scrubbed = LogSanitizer.sanitize(rawLog)

        // Ensure zero raw secrets survive
        assertFalse(scrubbed.contains("eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9"))
        assertFalse(scrubbed.contains("9f8e7d6c"))
        assertFalse(scrubbed.contains("csrf_secret_9988"))

        val renewalSecrets =
            "ac_time_value=bili_long_refresh_tok_123; LTP0=douyu_ltp0_secret_456; dy_auth=douyu_dy_auth_789; udb_passport=huya_pass_999; refresh_csrf=csrf_html_111; {\"ac_time_value\":\"json_ac_222\",\"LTP0\":\"json_ltp0_333\",\"serviceToken\":\"json_st_444\"}"
        val scrubbedRenewal = LogSanitizer.sanitize(renewalSecrets)
        assertFalse(scrubbedRenewal.contains("bili_long_refresh_tok_123"))
        assertFalse(scrubbedRenewal.contains("douyu_ltp0_secret_456"))
        assertFalse(scrubbedRenewal.contains("douyu_dy_auth_789"))
        assertFalse(scrubbedRenewal.contains("huya_pass_999"))
        assertFalse(scrubbedRenewal.contains("csrf_html_111"))
        assertFalse(scrubbedRenewal.contains("json_ac_222"))
        assertFalse(scrubbedRenewal.contains("json_ltp0_333"))
        assertFalse(scrubbedRenewal.contains("json_st_444"))
        assertTrue(scrubbedRenewal.contains("ac_time_value=***"))
        assertTrue(scrubbedRenewal.contains("LTP0=***"))
        assertTrue(scrubbedRenewal.contains("udb_passport=***"))

        val biliTicketAndRefreshUrls =
            "https://api.bilibili.com/bapis/bilibili.api.ticket.v1.Ticket/GenWebTicket?key_id=ec02&hexsign=9876543210fedcba9988&context%5Bts%5D=1797315131&csrf=real_bili_jct_secret_999 " +
                "https://passport.bilibili.com/x/passport-login/web/cookie/info?csrf=real_bili_jct_secret_888&qrcode_key=bili_qr_key_secret_777"
        val scrubbedBiliUrls = LogSanitizer.sanitizeUrl(biliTicketAndRefreshUrls)
        assertFalse(scrubbedBiliUrls.contains("real_bili_jct_secret_999"))
        assertFalse(scrubbedBiliUrls.contains("real_bili_jct_secret_888"))
        assertFalse(scrubbedBiliUrls.contains("bili_qr_key_secret_777"))
        assertFalse(scrubbedBiliUrls.contains("9876543210fedcba9988"))
        assertTrue(scrubbedBiliUrls.contains("csrf=***"))
        assertTrue(scrubbedBiliUrls.contains("qrcode_key=***"))
        assertTrue(scrubbedBiliUrls.contains("hexsign=9876...***"))
        assertFalse(scrubbed.contains("douyu_auth_secret_val"))
        assertFalse(scrubbed.contains("douyu_jwt_xyz"))
        assertFalse(scrubbed.contains("huya_biz_111"))
        assertFalse(scrubbed.contains("huya_cred_222"))
        assertFalse(scrubbed.contains("huya_l_333"))
        assertFalse(scrubbed.contains("debian_secret_tok_777"))
        assertFalse(scrubbed.contains("inline_paste_secret"))
        assertFalse(scrubbed.contains("ghp_SuperSecretTokenValue123456789"))
        assertFalse(scrubbed.contains("github_pat_11AABBCCDD_VerySecretToken987654"))
        assertFalse(scrubbed.contains("json_sess_val"))

        // Ensure expected replacement markers & safe diagnostic context remain intact
        assertTrue(scrubbed.contains("Authorization: Bearer ***"))
        assertTrue(scrubbed.contains("buvid3=***"))
        assertTrue(scrubbed.contains("SESSDATA=***"))
        assertTrue(scrubbed.contains("bili_jct=***"))
        assertTrue(scrubbed.contains("acf_auth=***"))
        assertTrue(scrubbed.contains("acf_jwt_token=***"))
        assertTrue(scrubbed.contains("udb_biztoken=***"))
        assertTrue(scrubbed.contains("udb_cred=***"))
        assertTrue(scrubbed.contains("udb_l=***"))
        assertTrue(scrubbed.contains("X-Paste-Token: ***"))
        assertTrue(scrubbed.contains("X-Paste-Token=***"))
        assertTrue(scrubbed.contains("githubToken=***"))
        assertTrue(scrubbed.contains("\"githubToken\":\"***\""))
        assertTrue(scrubbed.contains("\"safeKey\": \"visible\""))

        // Stream URL partial signature redaction + full credential scrubbing
        val rawStreamUrl =
            "https://al.flv.huya.com/src/12345.flv?wsSecret=abcdef012345678999&wsTime=67890&SESSDATA=leak_me_not&qn=10000"
        val cleanUrl = LogSanitizer.sanitizeUrl(rawStreamUrl)
        assertFalse(cleanUrl.contains("abcdef012345678999"))
        assertFalse(cleanUrl.contains("leak_me_not"))
        assertTrue(cleanUrl.contains("wsSecret=abcd...***"))
        assertTrue(cleanUrl.contains("SESSDATA=***"))
        assertTrue(cleanUrl.contains("qn=10000"))

        // Exception messages passing through LogSanitizer.sanitize (without explicit sanitizeUrl)
        // must also redact Kick/Twitch HLS ?token= & &sig= query parameters!
        val kickTwitchExceptionLog =
            "java.io.IOException: Kick HTTP 403 for https://fa723fc1b171.us-west-2.playback.live-video.net/api/video/v1/master.m3u8?token=eyJhbGciOiJFUzM4NCJ9.SuperSecretKickJwtPayload " +
                "Twitch: https://usher.ttvnw.net/api/v2/channel/hls/shroud.m3u8?sig=99887766554433221100abcdef&token=%7B%22channel%22%3A%22shroud%22%7D"
        val scrubbedEx = LogSanitizer.sanitize(kickTwitchExceptionLog)
        assertFalse(scrubbedEx.contains("SuperSecretKickJwtPayload"))
        assertFalse(scrubbedEx.contains("99887766554433221100abcdef"))
        assertTrue(scrubbedEx.contains("?token=eyJh...***"))
        assertTrue(scrubbedEx.contains("?sig=9988...***"))
    }

    @Test
    fun `LogSanitizer redacts Douyin and Kuaishou cookies, auth headers, JSON tokens, and anti-hotlink URL signatures`() {
        val rawFivePlatformSecrets = """
            DouyinHeaders:
            x-tt-passport-aid-sign: dy_passport_aid_secret_8899
            x-tt-passport-csrf-token: dy_header_csrf_secret_7766
            DouyinCookie: ttwid=1%7Cpublic_ttwid_ok; sessionid=dy_sess_secret_111; sid_tt=dy_sid_secret_222; passport_csrf_token=dy_csrf_secret_333
            KuaishouCookie: did=web_public_did_ok; passToken=ks_pass_secret_444; kuaishou.live.web_st=ks_web_st_secret_555; kuaishou.live.web_ph=ks_web_ph_secret_666
            KuaishouQr: qrLoginToken=ks_qr_login_tok_777&qrLoginSignature=ks_qr_sig_888
            JsonPayload: {"sessionid": "json_dy_sess_999", "kuaishou.live.web_st": "json_ks_st_000", "qrLoginToken": "json_ks_qr_123", "web_rid": "954422906607"}
        """.trimIndent()

        val scrubbed = LogSanitizer.sanitize(rawFivePlatformSecrets)

        // Zero raw Douyin or Kuaishou credentials may survive
        assertFalse(scrubbed.contains("dy_passport_aid_secret_8899"))
        assertFalse(scrubbed.contains("dy_header_csrf_secret_7766"))
        assertFalse(scrubbed.contains("dy_sess_secret_111"))
        assertFalse(scrubbed.contains("dy_sid_secret_222"))
        assertFalse(scrubbed.contains("dy_csrf_secret_333"))
        assertFalse(scrubbed.contains("ks_pass_secret_444"))
        assertFalse(scrubbed.contains("ks_web_st_secret_555"))
        assertFalse(scrubbed.contains("ks_web_ph_secret_666"))
        assertFalse(scrubbed.contains("ks_qr_login_tok_777"))
        assertFalse(scrubbed.contains("ks_qr_sig_888"))
        assertFalse(scrubbed.contains("json_dy_sess_999"))
        assertFalse(scrubbed.contains("json_ks_st_000"))
        assertFalse(scrubbed.contains("json_ks_qr_123"))

        // Safe diagnostic identifiers & redaction markers remain intact
        assertTrue(scrubbed.contains("x-tt-passport-aid-sign: ***"))
        assertTrue(scrubbed.contains("ttwid=***"))
        assertTrue(scrubbed.contains("sessionid=***"))
        assertTrue(scrubbed.contains("sid_tt=***"))
        assertTrue(scrubbed.contains("passport_csrf_token=***"))
        assertTrue(scrubbed.contains("did=***"))
        assertTrue(scrubbed.contains("passToken=***"))
        assertTrue(scrubbed.contains("kuaishou.live.web_st=***"))
        assertTrue(scrubbed.contains("kuaishou.live.web_ph=***"))
        assertTrue(scrubbed.contains("qrLoginToken=***"))
        assertTrue(scrubbed.contains("\"sessionid\":\"***\""))
        assertTrue(scrubbed.contains("\"kuaishou.live.web_st\":\"***\""))
        assertTrue(scrubbed.contains("\"web_rid\": \"954422906607\""))

        // Douyin API/WebSocket URL signatures: a_bogus, msToken, signature
        val douyinUrl =
            "https://live.douyin.com/webcast/room/web/enter/?aid=6383&web_rid=954422906607&msToken=MsTokAbcdef1234567890&a_bogus=ABogus9876543210xyz&signature=SigVal1234567890"
        val cleanDouyinUrl = LogSanitizer.sanitizeUrl(douyinUrl)
        assertFalse(cleanDouyinUrl.contains("MsTokAbcdef1234567890"))
        assertFalse(cleanDouyinUrl.contains("ABogus9876543210xyz"))
        assertFalse(cleanDouyinUrl.contains("SigVal1234567890"))
        assertTrue(cleanDouyinUrl.contains("web_rid=954422906607"))
        assertTrue(cleanDouyinUrl.contains("msToken=MsTo...***"))
        assertTrue(cleanDouyinUrl.contains("a_bogus=ABog...***"))
        assertTrue(cleanDouyinUrl.contains("signature=SigV...***"))

        // Kuaishou stream & API URL signatures: txSecret, auth_key, __NS_hxfalcon
        val kuaishouUrl =
            "https://tx-Adaptive.pull.yximgs.com/gifshow/stream_hd.flv?txSecret=9876abcdef543210&auth_key=1750000000-0-0- deadbeef123456".replace(" ", "") +
                "&__NS_hxfalcon=HUD_ FalconSecretToken998877".replace(" ", "") +
                "&passToken=leak_ks_pass"
        val cleanKuaishouUrl = LogSanitizer.sanitizeUrl(kuaishouUrl)
        assertFalse(cleanKuaishouUrl.contains("9876abcdef543210"))
        assertFalse(cleanKuaishouUrl.contains("deadbeef123456"))
        assertFalse(cleanKuaishouUrl.contains("FalconSecretToken998877"))
        assertFalse(cleanKuaishouUrl.contains("leak_ks_pass"))
        assertTrue(cleanKuaishouUrl.contains("txSecret=9876...***"))
        assertTrue(cleanKuaishouUrl.contains("auth_key=1750...***"))
        assertTrue(cleanKuaishouUrl.contains("__NS_hxfalcon=HUD_...***"))
        assertTrue(cleanKuaishouUrl.contains("passToken=***"))
    }

    @Test
    fun `writing over 5_5 MB strictly caps disk usage and exported output at 3_145_728 bytes on clean UTF-8 line boundaries`() {
        val logDir = tempFolder.newFolder("rolling_5mb_test")
        val logger = RollingFileLogger(logDir = logDir, ringBufferCapacity = 400, asyncDiskWrites = true)

        try {
            // Each entry has multi-byte UTF-8 Chinese characters + emoji (~185 UTF-8 bytes per scrubbed line).
            // 33,000 entries -> ~6.1 MB total written (> 5.5 MB requirement).
            val totalEntries = 33_000
            var totalGeneratedBytes = 0L

            for (i in 1..totalEntries) {
                val msg = "流光直播诊断测试条目 #$i · 弹幕帧率120Hz稳定 · B站/虎牙/斗鱼多线路无缝续流验证 🚀 SESSDATA=secret_$i"
                val entry = logger.log(
                    level = if (i % 25 == 0) LogLevel.WARN else LogLevel.INFO,
                    tag = "StreamEngine",
                    message = msg
                )
                totalGeneratedBytes += entry.formatLine().toByteArray(Charsets.UTF_8).size

                // Periodically spot-check disk cap mid-flight during rotations
                if (i % 6_000 == 0) {
                    val midDisk = logger.diskSizeBytes()
                    assertTrue(
                        "Disk size at entry $i exceeded 3MB: $midDisk",
                        midDisk <= RollingFileLogger.MAX_LOG_BYTES
                    )
                    assertTrue(
                        "Prev segment exceeded 1.5MB: ${logger.prevFile.length()}",
                        !logger.prevFile.exists() || logger.prevFile.length() <= RollingFileLogger.SEGMENT_MAX_BYTES
                    )
                    assertTrue(
                        "Current segment exceeded 1.5MB: ${logger.currentFile.length()}",
                        !logger.currentFile.exists() || logger.currentFile.length() <= RollingFileLogger.SEGMENT_MAX_BYTES
                    )
                }
            }

            assertTrue(
                "Expected test to write > 5.5 MB of logs, wrote $totalGeneratedBytes bytes",
                totalGeneratedBytes > 5_500_000L
            )

            // 1. Verify final on-disk size cap <= 3,145,728 bytes
            val finalDiskBytes = logger.diskSizeBytes()
            assertTrue("Expected both rolling segments to be active", finalDiskBytes > RollingFileLogger.SEGMENT_MAX_BYTES)
            assertTrue(
                "Final disk usage ($finalDiskBytes) must be <= ${RollingFileLogger.MAX_LOG_BYTES}",
                finalDiskBytes <= RollingFileLogger.MAX_LOG_BYTES
            )
            assertEquals(finalDiskBytes, logger.totalSizeBytes.value)

            // 2. Verify in-memory ring buffer holds newest 400 entries and sanitized secrets
            val recentEntries = logger.entries.value
            assertEquals(400, recentEntries.size)
            assertTrue(recentEntries.last().message.contains("条目 #$totalEntries"))
            assertFalse(recentEntries.last().message.contains("secret_$totalEntries"))
            assertTrue(recentEntries.last().message.contains("SESSDATA=***"))

            // 3. Verify exported bytes WITH a multi-line diagnostic header never exceed 3,145,728 bytes!
            // Force test even when prev + current + header would exceed 3 MB by filling near the rotation boundary:
            val header = buildString {
                appendLine("=== PureStream Diagnostic Log Report ===")
                appendLine("App: PureStream v1.0.1 | Android 17 (SDK 37)")
                appendLine("Device: Pixel 9 Pro | PageSize: 16384B (16KB)")
                appendLine("========================================")
            }

            val exportedBytes = logger.readCombinedLogBytes(header = header)
            assertTrue(
                "Exported bytes (${exportedBytes.size}) must be <= ${RollingFileLogger.MAX_LOG_BYTES}",
                exportedBytes.size <= RollingFileLogger.MAX_LOG_BYTES
            )

            val streamOut = ByteArrayOutputStream()
            val streamedCount = logger.exportToStream(streamOut, header = header)
            assertEquals(exportedBytes.size.toLong(), streamedCount)
            assertTrue(streamedCount <= RollingFileLogger.MAX_LOG_BYTES)

            // 4. Verify UTF-8 integrity (zero U+FFFD replacement chars) and clean line boundary after header!
            val exportedText = exportedBytes.toString(Charsets.UTF_8)
            assertFalse("Exported UTF-8 text must never contain broken multi-byte replacement char", exportedText.contains('\uFFFD'))
            assertTrue(exportedText.startsWith("=== PureStream Diagnostic Log Report ===\n"))

            val afterHeader = exportedText.substringAfter("========================================\n")
            val firstLogLine = afterHeader.lineSequence().first()
            assertTrue(
                "First retained log line after header must start on a clean timestamp boundary, got: $firstLogLine",
                firstLogLine.matches(Regex("""^\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}\.\d{3} [IW]/StreamEngine \[.*]: 流光直播诊断测试条目 #\d+ .*"""))
            )

            // Oldest entry #1 must be gone, newest entry #totalEntries must be retained at the end
            assertFalse(afterHeader.contains("条目 #1 "))
            assertTrue(afterHeader.trimEnd().endsWith("SESSDATA=***"))
            assertTrue(afterHeader.contains("条目 #$totalEntries "))
        } finally {
            logger.close()
        }
    }

    @Test
    fun `export trims oldest lines cleanly when prev plus current plus header exceeds 3 MB`() {
        val logDir = tempFolder.newFolder("exact_3mb_trim_test")
        val logger = RollingFileLogger(logDir = logDir, asyncDiskWrites = false)
        try {
            // Fill prev (~1.5 MB) and current (~1.499 MB) so prev + current is within ~1 KB of 3,145,728 bytes,
            // then export with a 4 KB header so header + prev + current > 3,145,728 bytes!
            val linePayload = "多字节中文边界裁剪验证_" + "A".repeat(140)
            var idx = 0
            while (true) {
                idx++
                logger.log(LogLevel.INFO, "TrimTest", "Line#$idx $linePayload")
                val prevLen = if (logger.prevFile.exists()) logger.prevFile.length() else 0L
                val currLen = if (logger.currentFile.exists()) logger.currentFile.length() else 0L
                if (prevLen > 1_500_000L && currLen > 1_571_500L) {
                    break
                }
            }

            val rawDisk = logger.diskSizeBytes()
            assertTrue("Disk size must still be <= 3MB ($rawDisk)", rawDisk <= RollingFileLogger.MAX_LOG_BYTES)

            val bigHeader = "=== Header ===\n" + ("# EnvMetadataLine=" + "X".repeat(90) + "\n").repeat(45) +
                "========================================\n"
            assertTrue("Header + rawDisk must exceed 3MB to trigger front line trimming", rawDisk + bigHeader.toByteArray().size > RollingFileLogger.MAX_LOG_BYTES)

            val exported = logger.readCombinedLogBytes(header = bigHeader)
            assertTrue(
                "Exported size (${exported.size}) must strictly be <= ${RollingFileLogger.MAX_LOG_BYTES}",
                exported.size <= RollingFileLogger.MAX_LOG_BYTES
            )
            // Also verify it utilized > 99.9% of the 3 MB budget (didn't drop an entire segment)
            assertTrue(exported.size > RollingFileLogger.MAX_LOG_BYTES - 1024)

            val text = exported.toString(Charsets.UTF_8)
            assertFalse(text.contains('\uFFFD'))
            val firstLineAfterHeader = text.substringAfter("========================================\n").lineSequence().first()
            assertTrue(
                "Must start cleanly at timestamp boundary: $firstLineAfterHeader",
                firstLineAfterHeader.matches(Regex("""^\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}\.\d{3} I/TrimTest \[.*]: Line#\d+ 多字节中文边界裁剪验证_.*"""))
            )
            assertTrue(text.contains("Line#$idx "))
        } finally {
            logger.close()
        }
    }

    @Test
    fun `startup hydration restores recent entries and synchronous crash stacktraces across restarts`() {
        val logDir = tempFolder.newFolder("hydrate_crash_test")
        val firstLogger = RollingFileLogger(logDir = logDir)
        firstLogger.log(LogLevel.INFO, "Player", "Opening stream room 999")
        firstLogger.logSync(
            level = LogLevel.ERROR,
            tag = "CrashHandler",
            message = "FATAL UNCAUGHT EXCEPTION on thread [main]",
            throwable = IllegalStateException("Codec surface lost acf_auth=secret_cookie_val")
        )
        firstLogger.close()

        // Simulate second app launch opening the existing log directory
        val secondLogger = RollingFileLogger(logDir = logDir)
        try {
            assertTrue(secondLogger.totalSizeBytes.value > 0L)
            val hydrated = secondLogger.entries.value
            assertEquals(2, hydrated.size)
            assertEquals("Player", hydrated[0].tag)
            assertEquals("CrashHandler", hydrated[1].tag)
            assertEquals(LogLevel.ERROR, hydrated[1].level)
            assertTrue(hydrated[1].message.contains("IllegalStateException: Codec surface lost acf_auth=***"))
            assertFalse(hydrated[1].message.contains("secret_cookie_val"))
        } finally {
            secondLogger.close()
        }
    }

    @Test
    fun `DiagnosticHttpInterceptor logs API requests and preserves 100 percent zero-copy on streaming FLV bodies`() {
        val logDir = tempFolder.newFolder("http_interceptor_test")
        val logger = RollingFileLogger(logDir = logDir, asyncDiskWrites = false)
        val flvStreamReadByInterceptor = AtomicBoolean(false)

        try {
            val client = OkHttpClient.Builder()
                .addInterceptor(DiagnosticHttpInterceptor(logger = logger))
                .addInterceptor { chain ->
                    val req = chain.request()
                    if (req.url.encodedPath.endsWith(".flv")) {
                        // Custom one-shot streaming ResponseBody that flags if anything reads bytes prematurely
                        val rawBuffer = Buffer().write(byteArrayOf(0x46, 0x4C, 0x56, 0x01))
                        val guardedSource = object : ForwardingSource(rawBuffer) {
                            override fun read(sink: Buffer, byteCount: Long): Long {
                                flvStreamReadByInterceptor.set(true)
                                return super.read(sink, byteCount)
                            }
                        }.buffer()

                        val streamingBody = object : ResponseBody() {
                            override fun contentType(): MediaType = "video/x-flv".toMediaType()
                            override fun contentLength(): Long = -1L
                            override fun source(): BufferedSource = guardedSource
                        }

                        Response.Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .header("Content-Type", "video/x-flv")
                            .body(streamingBody)
                            .build()
                    } else {
                        Response.Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(401)
                            .message("Unauthorized")
                            .header("Content-Type", "application/json")
                            .body("""{"error":"invalid token","SESSDATA":"should_be_scrubbed"}""".toResponseBody("application/json".toMediaType()))
                            .build()
                    }
                }
                .build()

            // 1. Execute streaming FLV call
            val flvReq = Request.Builder()
                .url("https://cdn.example.com/live/stream.flv?wsSecret=1234567890abcdef&SESSDATA=my_cookie")
                .build()
            client.newCall(flvReq).execute().use { resp ->
                assertEquals(200, resp.code)
                // Before the caller reads source(), interceptor MUST NOT have touched a single byte!
                assertFalse(
                    "DiagnosticHttpInterceptor must NEVER buffer or peek streaming FLV bodies!",
                    flvStreamReadByInterceptor.get()
                )
                // Caller can still read all 4 FLV magic bytes cleanly
                val magic = resp.body.bytes()
                assertEquals(4, magic.size)
                assertEquals(0x46.toByte(), magic[0])
            }

            // 2. Execute failing API call
            val apiReq = Request.Builder()
                .url("https://api.example.com/v1/user?bili_jct=secret_csrf")
                .build()
            client.newCall(apiReq).execute().use { resp ->
                assertEquals(401, resp.code)
            }

            val entries = logger.entries.value
            assertEquals(2, entries.size)

            val streamLog = entries[0]
            assertEquals(LogLevel.INFO, streamLog.level)
            assertTrue(streamLog.message.contains("[STREAM] GET"))
            assertTrue(streamLog.message.contains("wsSecret=1234...***"))
            assertTrue(streamLog.message.contains("SESSDATA=***"))
            assertFalse(streamLog.message.contains("my_cookie"))

            val apiWarnLog = entries[1]
            assertEquals(LogLevel.WARN, apiWarnLog.level)
            assertTrue(apiWarnLog.message.contains("401 GET"))
            assertTrue(apiWarnLog.message.contains("bili_jct=***"))
            assertTrue(apiWarnLog.message.contains("\"SESSDATA\":\"***\""))
            assertFalse(apiWarnLog.message.contains("should_be_scrubbed"))
        } finally {
            logger.close()
        }
    }

    @Test
    fun `online sharing defaults to the summary and never substitutes recent log details`() = runBlocking {
        AppLog.initForTest(tempFolder.newFolder())
        try {
            AppLog.i("Http", "GET https://example.org/live?room=PrivateRoom")
            AppLog.flush()
            assertTrue(AppLog.onlineShareText().isBlank())
            assertTrue(AppLog.onlineShareText(includeRecentLog = true).contains("PrivateRoom"))
            AppLog.i("WatchSession", "run=1797400000000 platform=huya v=1.4.11 why=end pid=77 endReason=close playMs=3210")
            AppLog.flush()
            val text = AppLog.onlineShareText()
            assertTrue(text, text.contains("playMs=3210"))
            assertFalse(text.contains("PrivateRoom"))
            assertFalse(text.contains("example.org"))
            assertFalse(AppLog.onlineShareText().contains("PrivateRoom"))
        } finally {
            AppLog.clear()
        }
    }

    @Test
    fun `AppLog suggested filename and export cap work end-to-end`() {
        val dir = tempFolder.newFolder("applog_facade_test")
        AppLog.initForTest(dir)
        AppLog.clear()

        AppLog.i("Boot", "Initialized with githubToken=ghp_1234567890abcdefXYZ")
        AppLog.w("Danmaku", "Heartbeat delayed")
        AppLog.flush()

        val exportedText = AppLog.exportLogText(includeHeader = true)
        assertTrue(exportedText.toByteArray(Charsets.UTF_8).size <= AppLog.MAX_LOG_BYTES)
        assertTrue(exportedText.contains("=== PureStream Diagnostic Log Report ==="))
        assertTrue(exportedText.contains("githubToken=***"))
        assertFalse(exportedText.contains("ghp_1234567890abcdefXYZ"))

        val fileName = AppLog.suggestedExportFileName(1_765_000_000_000L)
        assertTrue(
            "Expected PureStream_log_YYYYMMDD_HHmmss.log format, got $fileName",
            fileName.matches(Regex("""^PureStream_log_\d{8}_\d{6}\.log$"""))
        )

        AppLog.clear()
        assertEquals(0L, AppLog.totalSizeBytes.value)
        assertTrue(AppLog.entries.value.isEmpty())
    }

    @Test
    fun `RollingFileLogger entries performs zero snapshot allocations without subscribers and caches synchronous value queries`() {
        val logDir = tempFolder.newFolder("lazy_zero_alloc_test")
        val logger = RollingFileLogger(logDir = logDir, ringBufferCapacity = 100, asyncDiskWrites = false)
        try {
            for (i in 1..500) {
                logger.log(LogLevel.INFO, "Perf", "ZeroAllocEntry #$i")
            }

            // Zero ArrayList snapshots allocated while no collector is subscribed!
            assertEquals(0L, logger.snapshotAllocationCount.get())

            // Synchronous entries.value query lazily materializes and caches the latest 100 entries
            val firstRead = logger.entries.value
            assertEquals(100, firstRead.size)
            assertEquals("ZeroAllocEntry #401", firstRead.first().message)
            assertEquals("ZeroAllocEntry #500", firstRead.last().message)
            assertEquals(1L, logger.snapshotAllocationCount.get())

            // Subsequent read without intervening writes reuses cached snapshot with zero allocations
            val secondRead = logger.entries.value
            assertSame(firstRead, secondRead)
            assertEquals(1L, logger.snapshotAllocationCount.get())
        } finally {
            logger.close()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `RollingFileLogger and AppLog emit live Flow updates while subscribed and resume zero-allocation mode after unsubscribe`() = runTest {
        val logDir = tempFolder.newFolder("live_flow_subscribe_test")
        AppLog.initForTest(logDir)
        AppLog.clear()

        // 1. Log while unsubscribed -> zero snapshot allocations
        AppLog.i("Stream", "BeforeSubscribe #1")
        AppLog.i("Stream", "BeforeSubscribe #2")
        assertEquals(0L, AppLog.activeLoggerSnapshotAllocationsForTest)

        // 2. Subscribe via Flow (simulating DiagnosticLogSheet opening)
        val collectedSnapshots = CopyOnWriteArrayList<List<LogEntry>>()
        val collectorJob = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            AppLog.entries.collect { list ->
                collectedSnapshots.add(list)
            }
        }

        // Initial hydrated snapshot immediately delivered to subscriber
        assertTrue(collectedSnapshots.isNotEmpty())
        assertEquals(2, collectedSnapshots.last().size)
        assertEquals("BeforeSubscribe #2", collectedSnapshots.last().last().message)

        // 3. Log live entries while subscribed -> delivered immediately
        AppLog.w("Stream", "LiveSubscribed #3")
        AppLog.e("Stream", "LiveSubscribed #4")
        assertEquals(4, collectedSnapshots.last().size)
        assertEquals("LiveSubscribed #4", collectedSnapshots.last().last().message)

        // 4. Unsubscribe (simulating DiagnosticLogSheet closing) -> back to zero-allocation mode!
        collectorJob.cancel()
        val allocsAtUnsubscribe = AppLog.activeLoggerSnapshotAllocationsForTest

        for (i in 5..60) {
            AppLog.d("Stream", "AfterUnsubscribe #$i")
        }
        assertEquals(
            "Expected zero ArrayList snapshot allocations after unsubscribing",
            allocsAtUnsubscribe,
            AppLog.activeLoggerSnapshotAllocationsForTest
        )

        // Synchronous query still accurately reflects all 60 entries
        val finalEntries = AppLog.entries.value
        assertEquals(60, finalEntries.size)
        assertEquals("AfterUnsubscribe #60", finalEntries.last().message)
    }

    @Test
    fun `NetworkClientFactory normalizeImageUrl downsizes existing hdslb webp width suffixes only when smaller width requested`() {
        assertEquals(
            "https://i0.hdslb.com/bfs/face/avatar.jpg@140w.webp",
            NetworkClientFactory.normalizeImageUrl("http://i0.hdslb.com/bfs/face/avatar.jpg@200w.webp", widthPx = 140)
        )
        assertEquals(
            "https://i0.hdslb.com/bfs/live/cover.jpg@320w.webp",
            NetworkClientFactory.normalizeImageUrl("//i0.hdslb.com/bfs/live/cover.jpg@480w.webp", widthPx = 320)
        )
        // Larger requested width does not upscale an already-constrained suffix
        assertEquals(
            "https://i0.hdslb.com/bfs/face/avatar.jpg@200w.webp",
            NetworkClientFactory.normalizeImageUrl("https://i0.hdslb.com/bfs/face/avatar.jpg@200w.webp", widthPx = 540)
        )
    }

    @Test
    fun `LogSanitizer redacts extended CDN query signatures and compacts long HLS capability path blobs`() {
        val playlistBlob = "CtoFN4WU" + "A1b2C3d4E5f6G7h8I9j0".repeat(45) // 908 chars
        val segmentBlob = "CvMC74JU" + "Z9y8X7w6V5u4T3s2R1q0".repeat(40) // 808 chars
        val dnaBlob = "CnbJ" + "0123456789abcdef".repeat(16)

        val twitchPlaylistUrl = "https://aps13.playlist.ttvnw.net/v1/playlist/$playlistBlob.m3u8"
        assertEquals(
            "https://aps13.playlist.ttvnw.net/v1/playlist/CtoFN4WU...***.m3u8",
            LogSanitizer.sanitizeUrl(twitchPlaylistUrl)
        )

        val twitchSegmentUrl =
            "https://53a366344fbb.j.cloudfront.hls.ttvnw.net/v1/segment/$segmentBlob.ts?dna=$dnaBlob"
        assertEquals(
            "https://53a366344fbb.j.cloudfront.hls.ttvnw.net/v1/segment/CvMC74JU...***.ts?dna=CnbJ...***",
            LogSanitizer.sanitizeUrl(twitchSegmentUrl)
        )

        // Verify all new streamSignatureQueryRegex keys: wsAuth, dna, x-signature, Policy, Signature, Key-Pair-Id, hdnts, hyau
        val multiCdnUrl =
            "https://openflv.douyucdn2.cn/live/9999r.flv?wsAuth=9876abcdef543210&hyau=huyaAuthToken998877" +
                "&x-signature=xsig_secret_123456&Policy=eyJQb2xpY3kiOiJTZWNyZXQifQ&Signature=CloudFrontSig987654" +
                "&Key-Pair-Id=APKAIOSFODNN7EXAMPLE&hdnts=exp=1790000000~acl=/*~hmac=deadbeef"
        val cleanMultiCdn = LogSanitizer.sanitizeUrl(multiCdnUrl)
        assertTrue(cleanMultiCdn.contains("wsAuth=9876...***"))
        assertTrue(cleanMultiCdn.contains("hyau=huya...***"))
        assertTrue(cleanMultiCdn.contains("x-signature=xsig...***"))
        assertTrue(cleanMultiCdn.contains("Policy=eyJQ...***"))
        assertTrue(cleanMultiCdn.contains("Signature=Clou...***"))
        assertTrue(cleanMultiCdn.contains("Key-Pair-Id=APKA...***"))
        assertTrue(cleanMultiCdn.contains("hdnts=exp=...***"))
        assertFalse(cleanMultiCdn.contains("9876abcdef543210"))
        assertFalse(cleanMultiCdn.contains("huyaAuthToken998877"))
        assertFalse(cleanMultiCdn.contains("APKAIOSFODNN7EXAMPLE"))

        // Verify other media extensions (.m4s, .mp4, .aac, .cmfv, .cmfa) and extensionless /playlist/ & /segment/
        val longToken48 = "Tok48Pre_" + "x".repeat(39) // exactly 48 chars
        for (ext in listOf(".m3u8", ".ts", ".m4s", ".mp4", ".aac", ".cmfv", ".cmfa")) {
            assertEquals(
                "https://edge.cdn.example.com/live/v2/Tok48Pre...***$ext",
                LogSanitizer.sanitizeUrl("https://edge.cdn.example.com/live/v2/$longToken48$ext")
            )
        }
        assertEquals(
            "https://edge.cdn.example.com/v1/segment/Tok48Pre...***?seq=42",
            LogSanitizer.sanitizeUrl("https://edge.cdn.example.com/v1/segment/$longToken48?seq=42")
        )

        // Normal readable multi-segment paths and < 48-char filenames must NEVER be mangled
        val shortToken47 = "Short47_" + "y".repeat(39) // 47 chars (< 48)
        val readableUrl = "https://cdn.example.com/2026/12/15/live/room_12345/$shortToken47.m3u8?qn=10000"
        assertEquals(readableUrl, LogSanitizer.sanitizeUrl(readableUrl))
        val normalChunkUrl = "https://pull-hls.douyincdn.com/third/stream-115482938472_or4/chunk_00042.ts"
        assertEquals(normalChunkUrl, LogSanitizer.sanitizeUrl(normalChunkUrl))
    }

    @Test
    fun `NetworkClientFactory normalizeImageUrl rewrites Douyu dy1 covers to dy2 only when widthPx is at most 720`() {
        assertEquals("", NetworkClientFactory.normalizeImageUrl(null, widthPx = 480))
        assertEquals("", NetworkClientFactory.normalizeImageUrl("   ", widthPx = 480))

        assertEquals(
            "https://rpic.douyucdn.cn/asrpic/261215/9999_src_1710.avif/dy2",
            NetworkClientFactory.normalizeImageUrl(
                "https://rpic.douyucdn.cn/asrpic/261215/9999_src_1710.avif/dy1",
                widthPx = 540
            )
        )
        // Boundary widthPx == 720, HTTP -> HTTPS, uppercase host, and preserving ?query
        assertEquals(
            "https://RPIC.DOUYUCDN.CN/asrpic/261215/9999_src_1710.avif/dy2?ver=2&from=card",
            NetworkClientFactory.normalizeImageUrl(
                "http://RPIC.DOUYUCDN.CN/asrpic/261215/9999_src_1710.avif/dy1?ver=2&from=card",
                widthPx = 720
            )
        )
        // widthPx > 720 keeps raw 1080p /dy1 untouched
        assertEquals(
            "https://rpic.douyucdn.cn/asrpic/261215/9999_src_1710.avif/dy1",
            NetworkClientFactory.normalizeImageUrl(
                "https://rpic.douyucdn.cn/asrpic/261215/9999_src_1710.avif/dy1",
                widthPx = 721
            )
        )
        // Non-douyucdn.cn hosts or non-/dy1 suffixes are untouched
        assertEquals(
            "https://img.example.com/asrpic/9999.avif/dy1",
            NetworkClientFactory.normalizeImageUrl("https://img.example.com/asrpic/9999.avif/dy1", widthPx = 480)
        )
        assertEquals(
            "https://rpic.douyucdn.cn/asrpic/261215/9999_src_1710.avif/dy10",
            NetworkClientFactory.normalizeImageUrl(
                "https://rpic.douyucdn.cn/asrpic/261215/9999_src_1710.avif/dy10",
                widthPx = 480
            )
        )
    }
}
