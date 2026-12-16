package io.github.kasuganobot.stream.core.log

import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Test

class DebianPasteUploaderTest {

    @Test
    fun `uploadLog serializes OpenAPI JSON payload, sends X-Paste-Token, scrubs secrets, and parses response`() = runBlocking {
        val capturedBody = AtomicReference<String>()
        val capturedToken = AtomicReference<String?>()
        val capturedContentType = AtomicReference<String?>()

        val mockClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                assertEquals("https://paste.debian.net/api/v1/paste", req.url.toString())
                capturedToken.set(req.header("X-Paste-Token"))
                capturedContentType.set(req.body?.contentType()?.toString())

                val buf = Buffer()
                req.body?.writeTo(buf)
                capturedBody.set(buf.readUtf8())

                val respJson = """
                    {
                      "id": "9f8a7b6c",
                      "url": "https://paste.debian.net/hidden/9f8a7b6c/",
                      "digest": "del_digest_123",
                      "expires": 86400
                    }
                """.trimIndent()
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(respJson.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()

        val uploader = DebianPasteUploader(httpClient = mockClient)
        val rawLog = """
            === PureStream Diagnostic Log Report ===
            App: PureStream v1.0.1
            ========================================
            2026-12-14 18:50:00.001 I/Auth [main]: Cookie SESSDATA=top_secret_val; bili_jct=csrf_111
            2026-12-14 18:50:01.200 I/Player [main]: Ready
        """.trimIndent()

        val result = uploader.uploadLog(
            logText = rawLog,
            expireSeconds = 86_400,
            poster = "PureStream",
            apiToken = "my_debian_token_xyz"
        ).getOrThrow()

        assertEquals("https://paste.debian.net/hidden/9f8a7b6c/", result.url)
        assertEquals("9f8a7b6c", result.id)
        assertEquals("del_digest_123", result.digest)
        assertEquals(86_400, result.expiresSec)
        assertFalse(result.wasTruncated)
        assertTrue(result.uploadedBytes > 0)

        assertEquals("my_debian_token_xyz", capturedToken.get())
        assertTrue(capturedContentType.get().orEmpty().startsWith("application/json"))

        val root = Json.parseToJsonElement(capturedBody.get()).jsonObject
        assertEquals("PureStream", root["poster"]?.jsonPrimitive?.content)
        assertEquals("text", root["lang"]?.jsonPrimitive?.content)
        assertEquals(86_400, root["expire"]?.jsonPrimitive?.int)
        val sentCode = root["code"]?.jsonPrimitive?.content.orEmpty()
        assertFalse("Secrets must be scrubbed before upload!", sentCode.contains("top_secret_val"))
        assertTrue(sentCode.contains("SESSDATA=***"))
    }

    @Test
    fun `uploadLog preflights UTF8 bytes and retries with a smaller tail on size limits`() = runBlocking {
        for (triggerStatus in listOf(413, 400, 500)) {
            val callCount = AtomicInteger(0)
            val attemptCodeBytes = mutableListOf<Int>()
            val lastCodeContent = AtomicReference<String>()

            val mockClient = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val callNum = callCount.incrementAndGet()
                    val buf = Buffer()
                    chain.request().body?.writeTo(buf)
                    val jsonObj = Json.parseToJsonElement(buf.readUtf8()).jsonObject
                    val code = jsonObj["code"]!!.jsonPrimitive.content
                    val codeBytes = code.toByteArray(Charsets.UTF_8).size
                    attemptCodeBytes.add(codeBytes)
                    lastCodeContent.set(code)

                    if (callNum == 1) {
                        Response.Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(triggerStatus)
                            .message("Payload Too Large / Rejected")
                            .body("""{"error":"Length of code is not allowed to exceed 150kB"}""".toResponseBody("application/json".toMediaType()))
                            .build()
                    } else {
                        Response.Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(
                                """{"id":"tail512k","url":"https://paste.debian.net/hidden/tail512k/","expires":86400}"""
                                    .toResponseBody("application/json".toMediaType())
                            )
                            .build()
                    }
                }
                .build()

            // Build ~1.4 MB multi-line UTF-8 log with diagnostic header
            val bigLog = buildString(1_500_000) {
                appendLine("=== PureStream Diagnostic Log Report ===")
                appendLine("App: PureStream v1.0.1 | Android 17 (SDK 37)")
                appendLine("Device: Pixel 9 Pro | ABIs: arm64-v8a")
                appendLine("========================================")
                for (i in 1..10_000) {
                    appendLine("2026-12-14 18:55:00.123 I/LiveStream [main]: 诊断日志条目 #$i 多字节UTF8安全截断测试 🎬")
                }
            }

            val uploader = DebianPasteUploader(httpClient = mockClient)
            val res = uploader.uploadLog(logText = bigLog, expireSeconds = 86_400).getOrThrow()

            assertEquals(2, callCount.get())
            assertTrue(attemptCodeBytes.first() in 140_000..147_456)
            assertEquals(attemptCodeBytes.last(), res.uploadedBytes)
            assertTrue(attemptCodeBytes.last() < attemptCodeBytes.first())
            assertTrue(
                "Second attempt must be <= 96 KiB (${DebianPasteUploader.TAIL_FALLBACK_BYTES}), sent ${attemptCodeBytes[1]}",
                attemptCodeBytes[1] <= DebianPasteUploader.TAIL_FALLBACK_BYTES
            )
            assertTrue(res.wasTruncated)
            assertEquals("https://paste.debian.net/hidden/tail512k/", res.url)

            val retriedCode = lastCodeContent.get()
            assertFalse("Truncated UTF-8 must not contain broken chars", retriedCode.contains('\uFFFD'))
            assertTrue("Must preserve diagnostic header", retriedCode.startsWith("=== PureStream Diagnostic Log Report ==="))
            assertTrue("Must include truncation notice", retriedCode.contains(DebianPasteUploader.TRUNCATION_NOTICE))
            assertFalse("Oldest entry #1 must be truncated away", retriedCode.contains("条目 #1 "))
            assertTrue("Newest entry #10000 must be preserved", retriedCode.contains("条目 #10000 "))
        }
    }

    @Test
    fun `uploadLog falls back to multipart web form when REST API returns 501 502 or 503`() = runBlocking {
        val requestsSeen = mutableListOf<String>()
        val multipartBodyPreview = AtomicReference<String>()

        val mockClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                requestsSeen.add("${req.method} ${req.url.encodedPath}")
                if (req.url.encodedPath == "/api/v1/paste") {
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(503)
                        .message("Service Unavailable")
                        .body("""{"error":"API temporarily unavailable"}""".toResponseBody("application/json".toMediaType()))
                        .build()
                } else {
                    val buf = Buffer()
                    req.body?.writeTo(buf)
                    multipartBodyPreview.set(buf.readUtf8())
                    val html = """<html><body>Created: <a href="https://paste.debian.net/hidden/formfallback99/">link</a></body></html>"""
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(html.toResponseBody("text/html".toMediaType()))
                        .build()
                }
            }
            .build()

        val uploader = DebianPasteUploader(httpClient = mockClient)
        val result = uploader.uploadLog(
            logText = "=== Header ===\nline1\nline2\nline3\nline4",
            expireSeconds = 3600
        ).getOrThrow()

        assertEquals(listOf("POST /api/v1/paste", "POST /"), requestsSeen)
        assertEquals("https://paste.debian.net/hidden/formfallback99/", result.url)
        assertEquals("formfallback99", result.id)
        val formRaw = multipartBodyPreview.get()
        assertTrue(formRaw.contains("name=\"private\""))
        assertTrue(formRaw.contains("name=\"lang\""))
        assertTrue(formRaw.contains("name=\"code\""))
    }

    @Test
    fun `uploadLog retries HTTP 500 spam filter rejection by defanging URL schemes host dots bare www and 24+ hex digests while preserving paths`() = runBlocking {
        val callCount = AtomicInteger(0)
        val capturedCodes = mutableListOf<String>()

        val mockClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val callNum = callCount.incrementAndGet()
                val req = chain.request()
                assertEquals("https://paste.debian.net/api/v1/paste", req.url.toString())

                val buf = Buffer()
                req.body?.writeTo(buf)
                val bodyJson = Json.parseToJsonElement(buf.readUtf8()).jsonObject
                val codeText = bodyJson["code"]!!.jsonPrimitive.content
                capturedCodes.add(codeText)

                if (callNum == 1) {
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(500)
                        .message("Internal Server Error")
                        .body(
                            """{"error":"Spam detected: Content is primarily a list of links or hashes."}"""
                                .toResponseBody("application/json".toMediaType())
                        )
                        .build()
                } else {
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(
                            """{"id":"defanged200","url":"https://paste.debian.net/hidden/defanged200/","expires":3600}"""
                                .toResponseBody("application/json".toMediaType())
                        )
                        .build()
                }
            }
            .build()

        val urlDenseLog = """
            === PureStream Diagnostic Log Report ===
            App: PureStream v1.0.2 (pkg=io.github.kasuganobot.stream)
            ========================================
            2026-12-14 20:46:18.265 I/Http [worker-2]: <-- 200 GET https://mp.huya.com/cache.php?m=Live&do=profileRoom&roomid=60066&showSecret=1 (147ms)
            2026-12-14 20:46:18.386 I/Http [OkHttp https://cdnws.api.huya.com/..]: <-- 101 GET wss://cdnws.api.huya.com/ (114ms)
            2026-12-14 20:46:18.400 I/Danmaku [worker-3]: Fallback ws://broadcastlv.chat.bilibili.com:2244/sub & http://112.80.248.75:4483/live.flv
            2026-12-14 20:46:18.885 I/Http [ExoPlayer]: <-- 200 [STREAM] GET https://tx.flv.huya.com/src/1867489698-1867489698-8020807178526916608-10057.flv?ctype=huya_pc_exe&codec=264&ratio=8000&site=abb547413f956b598529a018686ea85a
            2026-12-14 20:47:11.977 I/Http [worker-1]: <-- 200 GET https://www.douyu.com/betard/2561707 (referer=www.bilibili.com/blackboard)
        """.trimIndent()

        val uploader = DebianPasteUploader(httpClient = mockClient)
        val result = uploader.uploadLog(logText = urlDenseLog, expireSeconds = 3600).getOrThrow()

        assertEquals(2, callCount.get())
        assertEquals("https://paste.debian.net/hidden/defanged200/", result.url)
        assertFalse(result.wasTruncated)

        // First attempt sends original sanitized URLs
        assertTrue(capturedCodes[0].contains("https://mp.huya.com/cache.php?m=Live&do=profileRoom&roomid=60066&showSecret=1"))

        // Second attempt defangs schemes + host dots + bare www + 24+ hex digests while preserving paths & queries
        val defanged = capturedCodes[1]
        assertTrue(defanged.contains("hxxps://mp[.]huya[.]com/cache.php?m=Live&do=profileRoom&roomid=60066&showSecret=1"))
        assertTrue(defanged.contains("wxss://cdnws[.]api[.]huya[.]com/"))
        assertTrue(defanged.contains("wxs://broadcastlv[.]chat[.]bilibili[.]com:2244/sub"))
        assertTrue(defanged.contains("http://<ip>:4483/live.flv"))
        assertTrue(
            defanged.contains(
                "hxxps://tx[.]flv[.]huya[.]com/src/1867489698-1867489698-8020807178526916608-10057.flv?ctype=huya_pc_exe&codec=264&ratio=8000&site=***"
            )
        )
        assertTrue(defanged.contains("hxxps://www[.]douyu[.]com/betard/2561707"))
        assertTrue(defanged.contains("referer=www[.]bilibili[.]com/blackboard"))
        assertFalse("No raw https:// URL should remain after defanging", defanged.contains("https://"))

        // Also verify spamRetry error reporting & 503 multipart fallback:
        val failRetryClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val isFirst = !Buffer().also { chain.request().body?.writeTo(it) }.readUtf8().contains("hxxps://")
                val (status, errBody) = if (isFirst) {
                    500 to """{"error":"Spam detected: Content is primarily a list of links or hashes."}"""
                } else {
                    429 to """{"error":"Too many paste requests from client IP"}"""
                }
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(status)
                    .message("Error")
                    .body(errBody.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()
        val failRes = DebianPasteUploader(httpClient = failRetryClient).uploadLog(urlDenseLog, expireSeconds = 3600)
        assertTrue(failRes.isFailure)
        val failMsg = failRes.exceptionOrNull()?.message.orEmpty()
        assertTrue("Must report spamRetry HTTP 429 code, got: $failMsg", failMsg.contains("HTTP 429"))
        assertTrue("Must report spamRetry detail, got: $failMsg", failMsg.contains("Too many paste requests"))
    }

    @Test
    fun `live paste_debian_net health with opt-in synthetic paste creation`() = runBlocking {
        assumeFalse(
            "Skip live paste.debian.net verification on GitHub Actions unless RUN_LIVE_TESTS=true",
            System.getenv("GITHUB_ACTIONS") == "true" && System.getenv("RUN_LIVE_TESTS") != "true"
        )

        val uploader = DebianPasteUploader()

        // 1. Verify /api/v1/health
        val healthy = uploader.checkHealth().getOrThrow()
        assertTrue("Expected paste.debian.net /api/v1/health to be healthy", healthy)

        // Creating a third-party paste has a lasting external side effect. Only run
        // this optional part when explicitly requested. Health and mock requests always run.
        if (System.getenv("RUN_LIVE_PASTE_UPLOAD") != "true") return@runBlocking

        // 2. Verify live unauthenticated /api/v1/paste creation with short 1-hour expiry (3600s)
        //    using a 64-line URL-dense diagnostic log (>90% I/Http URL lines mirroring real failing device logs)
        val urlDenseDiagnosticLog = buildString {
            appendLine("=== PureStream Diagnostic Log Report ===")
            appendLine("ExportedAt: 2026-12-14 21:13:16.520 +0800")
            appendLine("App: PureStream v1.0.2 (pkg=io.github.kasuganobot.stream, build=debug)")
            appendLine("Android: 17 (SDK 37) | KernelPageSize: 16384B (16KB)")
            appendLine("========================================")
            appendLine("2026-12-14 21:00:00.102 I/AppInit [main]: PureStream diagnostic logger initialized (cookie SESSDATA=secret_must_not_leak)")
            for (i in 1..20) {
                val sec = (i % 60).toString().padStart(2, '0')
                appendLine("2026-12-14 21:01:$sec.120 I/Http [worker-1]: <-- 200 GET https://mp.huya.com/cache.php?m=Live&do=profileRoom&roomid=60066&showSecret=1 (147ms, ct=text/html, len=-)")
                appendLine("2026-12-14 21:01:$sec.240 I/Http [worker-2]: <-- 200 GET https://www.douyu.com/betard/2561707 (115ms, ct=application/json, len=-)")
                appendLine("2026-12-14 21:01:$sec.360 I/Http [ExoPlayer]: <-- 200 [STREAM] GET https://tx.flv.huya.com/src/1867489698-1867489698-8020807178526916608-10057.flv?wsTime=6b21369a&seqid=2996907694914&ctype=huya_pc_exe&site=abb547413f956b598529a018686ea85a&codec=264 (249ms, ct=video/x-flv)")
            }
        }.trimEnd()

        val uploadRes = uploader.uploadLog(
            logText = urlDenseDiagnosticLog,
            expireSeconds = 3600,
            poster = "PureStreamTest"
        ).getOrThrow()

        assertNotNull(uploadRes)
        assertTrue(
            "Expected https://paste.debian.net/... URL, got: ${uploadRes.url}",
            uploadRes.url.startsWith("https://paste.debian.net/")
        )
        assertTrue("Expected non-blank paste ID", uploadRes.id.isNotBlank())
        assertFalse(uploadRes.wasTruncated)
    }
}
