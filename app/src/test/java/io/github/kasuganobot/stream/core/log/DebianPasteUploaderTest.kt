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
    fun `uploadLog automatically retries with newest 512 KB tail preserving header on HTTP 413 or 400`() = runBlocking {
        for (triggerStatus in listOf(413, 400)) {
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
                            .body("""{"error":"Request payload exceeds size limit"}""".toResponseBody("application/json".toMediaType()))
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
            assertTrue("First attempt should send > 1 MB, sent ${attemptCodeBytes[0]}", attemptCodeBytes[0] > 1_000_000)
            assertTrue(
                "Second attempt must be <= 512 KB (${DebianPasteUploader.TAIL_FALLBACK_BYTES}), sent ${attemptCodeBytes[1]}",
                attemptCodeBytes[1] <= DebianPasteUploader.TAIL_FALLBACK_BYTES
            )
            assertTrue(res.wasTruncated)
            assertEquals("https://paste.debian.net/hidden/tail512k/", res.url)

            val retriedCode = lastCodeContent.get()
            assertFalse("Truncated UTF-8 must not contain broken chars", retriedCode.contains('\uFFFD'))
            assertTrue("Must preserve diagnostic header", retriedCode.startsWith("=== PureStream Diagnostic Log Report ==="))
            assertTrue("Must include 512 KB truncation notice", retriedCode.contains(DebianPasteUploader.TRUNCATION_NOTICE))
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
    fun `live paste_debian_net health and short-lived diagnostic paste upload succeed end-to-end`() = runBlocking {
        assumeFalse(
            "Skip live paste.debian.net verification on GitHub Actions unless RUN_LIVE_TESTS=true",
            System.getenv("GITHUB_ACTIONS") == "true" && System.getenv("RUN_LIVE_TESTS") != "true"
        )

        val uploader = DebianPasteUploader()

        // 1. Verify /api/v1/health
        val healthy = uploader.checkHealth().getOrThrow()
        assertTrue("Expected paste.debian.net /api/v1/health to be healthy", healthy)

        // 2. Verify live unauthenticated /api/v1/paste creation with short 1-hour expiry (3600s)
        val sampleDiagnosticLog = """
            === PureStream Diagnostic Log Report ===
            ExportedAt: 2026-12-14 18:55:00.000 +0800
            App: PureStream v1.0.1 (build=debug)
            Android: 17 (SDK 37) | KernelPageSize: 16384B (16KB)
            RollingLogDiskBytes: 512 / 3145728 bytes (3.00 MB cap)
            ========================================
            2026-12-14 18:54:58.102 I/AppInit [main]: PureStream diagnostic logger initialized
            2026-12-14 18:54:58.450 I/Http [OkHttp]: <-- 200 GET https://api.live.bilibili.com/xlive/web-interface/v1/second/getList (112ms, ct=application/json)
            2026-12-14 18:54:59.015 I/StreamPlayer [main]: Hardware MediaCodec 120Hz surface attached (cookie SESSDATA=secret_must_not_leak)
            2026-12-14 18:54:59.320 I/Danmaku [DefaultDispatcher-worker-2]: Connected heartbeat ok
        """.trimIndent()

        val uploadRes = uploader.uploadLog(
            logText = sampleDiagnosticLog,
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
