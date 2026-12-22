package io.github.kasuganobot.stream.updater

import android.content.ContextWrapper
import com.sun.net.httpserver.HttpServer
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.buffer
import okio.source
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class GithubReleaseUpdaterTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class TestCacheContext(private val testCacheDir: File) : ContextWrapper(null) {
        override fun getCacheDir(): File = testCacheDir
        override fun getPackageName(): String = "io.github.kasuganobot.stream"
    }

    private fun buildMinimalApkZipBytes(
        includeManifest: Boolean = true,
        nativeAbis: List<String> = emptyList()
    ): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            if (includeManifest) {
                zos.putNextEntry(ZipEntry("AndroidManifest.xml"))
                zos.write(byteArrayOf(0x03, 0x00, 0x08, 0x00))
                zos.closeEntry()
            }
            for (abi in nativeAbis) {
                zos.putNextEntry(ZipEntry("lib/$abi/libfoo.so"))
                zos.write(byteArrayOf(0x7F, 0x45, 0x4C, 0x46))
                zos.closeEntry()
            }
        }
        return baos.toByteArray()
    }

    @Test
    fun `toReleaseUpdateInfo picks arm64-v8a APK over other ABIs and handles nullable JSON fields`() {
        val sampleJson = """
            {
              "tag_name": "v1.2.0",
              "name": null,
              "body": "### 更新内容\n- Android 17 120Hz 弹幕优化",
              "draft": false,
              "prerelease": false,
              "published_at": "2026-12-14T08:00:00Z",
              "html_url": "https://github.com/Kasugano-bot/stream/releases/tag/v1.2.0",
              "assets": [
                {
                  "id": 101,
                  "name": "PureStream-v1.2.0-armeabi-v7a-release.apk",
                  "size": 14000000,
                  "browser_download_url": "https://github.com/Kasugano-bot/stream/releases/download/v1.2.0/armeabi.apk",
                  "url": "https://api.github.com/repos/Kasugano-bot/stream/releases/assets/101"
                },
                {
                  "id": 102,
                  "name": "PureStream-v1.2.0-universal-release.apk.sha256",
                  "size": 96,
                  "browser_download_url": "https://github.com/Kasugano-bot/stream/releases/download/v1.2.0/sha256",
                  "url": "https://api.github.com/repos/Kasugano-bot/stream/releases/assets/102"
                },
                {
                  "id": 103,
                  "name": "PureStream-v1.2.0-arm64-v8a-release.apk",
                  "size": 16500000,
                  "browser_download_url": "https://github.com/Kasugano-bot/stream/releases/download/v1.2.0/arm64.apk",
                  "url": "https://api.github.com/repos/Kasugano-bot/stream/releases/assets/103"
                },
                {
                  "id": 104,
                  "name": "PureStream-v1.2.0-x86_64-release.apk",
                  "size": 17200000,
                  "browser_download_url": "https://github.com/Kasugano-bot/stream/releases/download/v1.2.0/x86_64.apk",
                  "url": "https://api.github.com/repos/Kasugano-bot/stream/releases/assets/104"
                }
              ]
            }
        """.trimIndent()

        val dto = GithubReleaseUpdater.parseSingleRelease(sampleJson)
        val info = GithubReleaseUpdater.toReleaseUpdateInfo(
            release = dto,
            currentVersion = "1.0.0",
            supportedAbis = listOf("arm64-v8a", "armeabi-v7a")
        )

        assertTrue(info.hasUpdate)
        assertEquals("v1.2.0", info.latestTagName)
        assertEquals("1.2.0", info.latestVersionName)
        assertEquals("v1.2.0", info.releaseTitle) // falls back to tag_name when name is null
        assertEquals("PureStream-v1.2.0-arm64-v8a-release.apk", info.apkAssetName)
        assertEquals(16500000L, info.apkSizeBytes)
        assertEquals(
            "https://github.com/Kasugano-bot/stream/releases/download/v1.2.0/arm64.apk",
            info.browserDownloadUrl
        )
        assertEquals(
            "https://api.github.com/repos/Kasugano-bot/stream/releases/assets/103",
            info.apiAssetUrl
        )
    }

    @Test
    fun `selectBestApkAsset prefers universal APK when no arm64 split exists`() {
        val assets = listOf(
            GithubReleaseUpdater.GithubAssetDto(
                id = 1,
                name = "PureStream-v1.1.0-x86_64-release.apk"
            ),
            GithubReleaseUpdater.GithubAssetDto(
                id = 2,
                name = "PureStream-v1.1.0-release.apk"
            )
        )
        val best = GithubReleaseUpdater.selectBestApkAsset(assets)
        assertNotNull(best)
        assertEquals("PureStream-v1.1.0-release.apk", best?.name)
    }

    @Test
    fun `isValidApkFile validates non-empty ZIP APK magic bytes 0x50 0x4B 0x03 0x04`() {
        val validApk = tempFolder.newFile("valid.apk").apply {
            writeBytes(byteArrayOf(0x50, 0x4B, 0x03, 0x04, 0x14, 0x00, 0x00, 0x00))
        }
        val emptyApk = tempFolder.newFile("empty.apk")
        val shortApk = tempFolder.newFile("short.apk").apply {
            writeBytes(byteArrayOf(0x50, 0x4B, 0x03))
        }
        val htmlErrorPage = tempFolder.newFile("login.apk").apply {
            writeText("<!DOCTYPE html><html><body>Not Found</body></html>")
        }

        assertTrue(GithubReleaseUpdater.isValidApkFile(validApk))
        assertFalse(GithubReleaseUpdater.isValidApkFile(emptyApk))
        assertFalse(GithubReleaseUpdater.isValidApkFile(shortApk))
        assertFalse(GithubReleaseUpdater.isValidApkFile(htmlErrorPage))
    }

    @Test
    fun `checkForUpdate falls back to releases list on 404 and reports Chinese hint when private or missing`() = runBlocking {
        // Case 1: /releases/latest -> 404, /releases?per_page=5 -> 200 with pre-release
        val preReleaseClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val path = chain.request().url.encodedPath
                val (code, body) = if (path.endsWith("/releases/latest")) {
                    404 to """{"message":"Not Found"}"""
                } else {
                    200 to """
                        [
                          {
                            "tag_name": "v1.1.0-rc.1",
                            "name": "1.1.0 RC1",
                            "body": "Pre-release changelog",
                            "draft": false,
                            "prerelease": true,
                            "assets": [
                              {
                                "id": 9,
                                "name": "PureStream-v1.1.0-rc.1-universal.apk",
                                "size": 1024,
                                "browser_download_url": "https://example.com/rc1.apk",
                                "url": "https://api.github.com/repos/o/r/releases/assets/9"
                              }
                            ]
                          }
                        ]
                    """.trimIndent()
                }
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(code)
                    .message(if (code == 200) "OK" else "Not Found")
                    .body(body.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()

        val updater1 = GithubReleaseUpdater(
            context = TestCacheContext(tempFolder.newFolder("cache1")),
            httpClient = preReleaseClient,
            currentVersionName = "1.0.0",
            apiBaseUrl = "https://api.github.com"
        )
        val res1 = updater1.checkForUpdate(owner = "Kasugano-bot", repo = "stream", githubToken = "")
        assertTrue(res1.isSuccess)
        val state1 = updater1.state.value
        assertTrue(state1 is UpdateDownloadState.Available)
        assertEquals("v1.1.0-rc.1", (state1 as UpdateDownloadState.Available).info.latestTagName)

        // Case 2: Both /releases/latest and /releases?per_page=5 return 404 without token
        val private404Client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(404)
                    .message("Not Found")
                    .body("""{"message":"Not Found"}""".toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()

        val updater2 = GithubReleaseUpdater(
            context = TestCacheContext(tempFolder.newFolder("cache2")),
            httpClient = private404Client,
            currentVersionName = "1.0.0",
            apiBaseUrl = "https://api.github.com"
        )
        val res2 = updater2.checkForUpdate(owner = "Kasugano-bot", repo = "private-stream", githubToken = "")
        assertTrue(res2.isFailure)
        val state2 = updater2.state.value
        assertTrue(state2 is UpdateDownloadState.Error)
        val errState = state2 as UpdateDownloadState.Error
        assertTrue(errState.isPrivateOrNotFound)
        assertTrue(errState.message.contains("GitHub Token"))
        assertTrue(errState.message.contains("Public") || errState.message.contains("公开"))
    }

    @Test
    fun `downloadUpdate handles private repo API redirect stripping Authorization across ports and validates APK magic`() = runBlocking {
        val fakeApkPayload = buildMinimalApkZipBytes(
            includeManifest = true,
            nativeAbis = listOf("arm64-v8a")
        )

        val apiAuthHeader = AtomicReference<String?>()
        val apiAcceptHeader = AtomicReference<String?>()
        val cdnAuthHeader = AtomicReference<String?>("UNSET")

        // Server B simulates objects.githubusercontent.com (different origin port -> cross-origin in OkHttp)
        val cdnServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        cdnServer.createContext("/github-production-release-asset/purestream.apk") { exchange ->
            cdnAuthHeader.set(exchange.requestHeaders.getFirst("Authorization"))
            exchange.responseHeaders.add("Content-Type", "application/vnd.android.package-archive")
            exchange.sendResponseHeaders(200, fakeApkPayload.size.toLong())
            exchange.responseBody.use { it.write(fakeApkPayload) }
        }
        cdnServer.start()

        // Server A simulates api.github.com returning 302 redirect to Server B
        val apiServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val cdnPort = cdnServer.address.port
        apiServer.createContext("/repos/Kasugano-bot/stream/releases/assets/777") { exchange ->
            apiAuthHeader.set(exchange.requestHeaders.getFirst("Authorization"))
            apiAcceptHeader.set(exchange.requestHeaders.getFirst("Accept"))
            exchange.responseHeaders.add(
                "Location",
                "http://127.0.0.1:$cdnPort/github-production-release-asset/purestream.apk"
            )
            exchange.sendResponseHeaders(302, -1)
            exchange.close()
        }
        apiServer.start()

        try {
            val apiPort = apiServer.address.port
            val cacheDir = tempFolder.newFolder("private_dl_cache")
            val updater = GithubReleaseUpdater(
                context = TestCacheContext(cacheDir),
                httpClient = OkHttpClient.Builder()
                    .followRedirects(true)
                    .followSslRedirects(true)
                    .build(),
                currentVersionName = "1.0.0",
                apiBaseUrl = "http://127.0.0.1:$apiPort",
                supportedAbisProvider = { listOf("arm64-v8a", "armeabi-v7a") }
            )

            val info = io.github.kasuganobot.stream.core.model.ReleaseUpdateInfo(
                currentVersionName = "1.0.0",
                latestTagName = "v1.2.0",
                latestVersionName = "1.2.0",
                hasUpdate = true,
                releaseTitle = "v1.2.0",
                releaseNotes = "Private release",
                publishedAt = "2026-12-14T08:00:00Z",
                apkAssetName = "PureStream-v1.2.0-arm64-v8a.apk",
                apkSizeBytes = fakeApkPayload.size.toLong(),
                browserDownloadUrl = "http://127.0.0.1:$cdnPort/should-not-be-called-directly",
                apiAssetUrl = "http://127.0.0.1:$apiPort/repos/Kasugano-bot/stream/releases/assets/777",
                htmlReleaseUrl = "https://github.com/Kasugano-bot/stream/releases/tag/v1.2.0"
            )

            val downloadResult = updater.downloadUpdate(
                info = info,
                githubToken = "github_pat_readonly_12345"
            )
            assertTrue(downloadResult.isSuccess)

            // Verify API server received Bearer token + Accept: application/octet-stream
            assertEquals("Bearer github_pat_readonly_12345", apiAuthHeader.get())
            assertEquals("application/octet-stream", apiAcceptHeader.get())
            // Verify cross-origin redirect stripped Authorization header automatically!
            assertNull(cdnAuthHeader.get())

            val state = updater.state.value
            assertTrue(state is UpdateDownloadState.ReadyToInstall)
            val apkFile = (state as UpdateDownloadState.ReadyToInstall).apkFile
            assertEquals(File(cacheDir, "updates/PureStream-v1.2.0-arm64-v8a.apk"), apkFile)
            assertTrue(GithubReleaseUpdater.isValidApkFile(apkFile))
            assertEquals(fakeApkPayload.size.toLong(), apkFile.length())
        } finally {
            apiServer.stop(0)
            cdnServer.stop(0)
        }
    }

    @Test
    fun `downloadUpdate uses browserDownloadUrl when githubToken is blank and rejects invalid magic bytes`() = runBlocking {
        val badHtmlClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                assertEquals("https://github.com/Kasugano-bot/stream/releases/download/v1.1.0/app.apk", chain.request().url.toString())
                assertNull(chain.request().header("Authorization"))
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body("<html>Error Page</html>".toResponseBody("text/html".toMediaType()))
                    .build()
            }
            .build()

        val cacheDir = tempFolder.newFolder("public_bad_magic_cache")
        val updater = GithubReleaseUpdater(
            context = TestCacheContext(cacheDir),
            httpClient = badHtmlClient,
            currentVersionName = "1.0.0",
            apiBaseUrl = "https://api.github.com"
        )

        val info = io.github.kasuganobot.stream.core.model.ReleaseUpdateInfo(
            currentVersionName = "1.0.0",
            latestTagName = "v1.1.0",
            latestVersionName = "1.1.0",
            hasUpdate = true,
            releaseTitle = "v1.1.0",
            releaseNotes = "",
            publishedAt = "",
            apkAssetName = "PureStream-v1.1.0.apk",
            apkSizeBytes = 23L,
            browserDownloadUrl = "https://github.com/Kasugano-bot/stream/releases/download/v1.1.0/app.apk",
            apiAssetUrl = "https://api.github.com/repos/Kasugano-bot/stream/releases/assets/1",
            htmlReleaseUrl = "https://github.com/Kasugano-bot/stream/releases/tag/v1.1.0"
        )

        val res = updater.downloadUpdate(info = info, githubToken = "")
        assertTrue(res.isFailure)
        assertTrue(updater.state.value is UpdateDownloadState.Error)
        assertFalse(File(cacheDir, "updates/PureStream-v1.1.0.apk").exists())
    }

    @Test
    fun `checkForUpdate caches successful responses for 60s by owner repo trimmed token and version without caching failures`() = runBlocking {
        var clockMs = 1_000L
        val networkCalls = AtomicInteger(0)
        var shouldFail = true
        var returnedTag = "v1.2.1"

        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val count = networkCalls.incrementAndGet()
                if (shouldFail) {
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(502)
                        .message("Bad Gateway")
                        .body("""{"message":"upstream error $count"}""".toResponseBody("application/json".toMediaType()))
                        .build()
                } else {
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(
                            """
                            {
                              "tag_name": "$returnedTag",
                              "name": "PureStream $returnedTag",
                              "draft": false,
                              "prerelease": false,
                              "assets": []
                            }
                            """.trimIndent().toResponseBody("application/json".toMediaType())
                        )
                        .build()
                }
            }
            .build()

        val updater = GithubReleaseUpdater(
            context = TestCacheContext(tempFolder.newFolder("cache_60s")),
            httpClient = client,
            currentVersionName = "1.0.0",
            apiBaseUrl = "https://api.github.com",
            monotonicClockMs = { clockMs }
        )

        // 1. Failure must NEVER be cached -> immediate retry hits network cleanly
        val failRes = updater.checkForUpdate(owner = "Kasugano-bot", repo = "stream", githubToken = " tok_a ")
        assertTrue(failRes.isFailure)
        assertEquals(1, networkCalls.get())

        shouldFail = false
        val firstOk = updater.checkForUpdate(owner = "Kasugano-bot", repo = "stream", githubToken = "tok_a")
        assertTrue(firstOk.isSuccess)
        assertEquals("v1.2.1", firstOk.getOrThrow().latestTagName)
        assertEquals(2, networkCalls.get())

        // 2. Within 60s (59,999ms later) with whitespace-trimmed token -> returns cached Result with ZERO HTTP calls
        clockMs += 59_999L
        returnedTag = "v1.3.0"
        updater.resetState()
        val cachedOk = updater.checkForUpdate(owner = "Kasugano-bot", repo = "stream", githubToken = "  tok_a  ")
        assertTrue(cachedOk.isSuccess)
        assertEquals("v1.2.1", cachedOk.getOrThrow().latestTagName)
        assertEquals(2, networkCalls.get())
        assertTrue("Cache hit must still restore Available state", updater.state.value is UpdateDownloadState.Available)

        // 3. Different key (different token or repo) misses cache and queries network
        val otherRepoOk = updater.checkForUpdate(owner = "Kasugano-bot", repo = "other-repo", githubToken = "tok_a")
        assertTrue(otherRepoOk.isSuccess)
        assertEquals("v1.3.0", otherRepoOk.getOrThrow().latestTagName)
        assertEquals(3, networkCalls.get())

        // 4. force = true bypasses and refreshes the cache immediately even before 60s expires
        val forcedOk = updater.checkForUpdate(
            owner = "Kasugano-bot",
            repo = "stream",
            githubToken = "tok_a",
            force = true
        )
        assertTrue(forcedOk.isSuccess)
        assertEquals("v1.3.0", forcedOk.getOrThrow().latestTagName)
        assertEquals(4, networkCalls.get())

        // Subsequent non-forced call within 60s of the forced refresh gets the refreshed v1.3.0
        returnedTag = "v1.4.0"
        val afterForceCached = updater.checkForUpdate(owner = "Kasugano-bot", repo = "stream", githubToken = "tok_a")
        assertEquals("v1.3.0", afterForceCached.getOrThrow().latestTagName)
        assertEquals(4, networkCalls.get())

        // 5. Advancing >= 60,000ms expires the cache and fetches v1.4.0
        clockMs += 60_000L
        val expiredRefresh = updater.checkForUpdate(owner = "Kasugano-bot", repo = "stream", githubToken = "tok_a")
        assertEquals("v1.4.0", expiredRefresh.getOrThrow().latestTagName)
        assertEquals(5, networkCalls.get())
    }

    @Test
    fun `checkForUpdate uses awaitCancellable to abort in-flight OkHttp call on coroutine cancellation`() = runBlocking {
        val enteredInterceptor = CountDownLatch(1)
        val callCanceledObserved = AtomicBoolean(false)
        val unblockLatch = CountDownLatch(1)

        val hangingClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                enteredInterceptor.countDown()
                unblockLatch.await(5, TimeUnit.SECONDS)
                if (chain.call().isCanceled()) {
                    callCanceledObserved.set(true)
                    throw IOException("Canceled")
                }
                error("Expected OkHttp Call to be canceled")
            }
            .build()

        val updater = GithubReleaseUpdater(
            context = TestCacheContext(tempFolder.newFolder("cancel_check_cache")),
            httpClient = hangingClient,
            currentVersionName = "1.0.0",
            apiBaseUrl = "https://api.github.com"
        )

        val job = launch(Dispatchers.Default) {
            updater.checkForUpdate(owner = "Kasugano-bot", repo = "stream")
        }

        assertTrue("Expected request to enter OkHttp interceptor", enteredInterceptor.await(3, TimeUnit.SECONDS))
        job.cancel()
        unblockLatch.countDown()
        job.join()

        assertTrue(job.isCancelled)
        // Wait briefly for OkHttp worker thread to observe cancel before returning
        var spins = 0
        while (!callCanceledObserved.get() && spins < 50) {
            Thread.sleep(10)
            spins++
        }
        assertTrue("Cancelling checkForUpdate must immediately cancel the OkHttp Call", callCanceledObserved.get())
        assertEquals(UpdateDownloadState.Idle, updater.state.value)
    }

    @Test
    fun `downloadUpdate purges stale APK and part files resets state to Idle on cancellation and caps release JSON`() = runBlocking {
        val cacheDir = tempFolder.newFolder("cancel_dl_and_purge_cache")
        val updatesDir = File(cacheDir, "updates").apply { mkdirs() }
        val staleApk = File(updatesDir, "PureStream-v0.9.0-arm64-v8a.apk").apply { writeBytes(ByteArray(32)) }
        val stalePart = File(updatesDir, "PureStream-v1.0.0-arm64-v8a.apk.part").apply { writeBytes(ByteArray(16)) }

        val pipedOut = PipedOutputStream()
        val pipedIn = PipedInputStream(pipedOut, 64 * 1024)
        val streamingStarted = CountDownLatch(1)

        val streamingClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val body = pipedIn.source().buffer()
                    .asResponseBody("application/vnd.android.package-archive".toMediaType(), 128 * 1024L)
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(body)
                    .build()
            }
            .build()

        val updater = GithubReleaseUpdater(
            context = TestCacheContext(cacheDir),
            httpClient = streamingClient,
            currentVersionName = "1.0.0"
        )
        val info = io.github.kasuganobot.stream.core.model.ReleaseUpdateInfo(
            currentVersionName = "1.0.0",
            latestTagName = "v1.2.0",
            latestVersionName = "1.2.0",
            hasUpdate = true,
            releaseTitle = "v1.2.0",
            releaseNotes = "",
            publishedAt = "",
            apkAssetName = "PureStream-v1.2.0-arm64-v8a.apk",
            apkSizeBytes = 128 * 1024L,
            browserDownloadUrl = "https://github.com/Kasugano-bot/stream/releases/download/v1.2.0/app.apk",
            apiAssetUrl = "",
            htmlReleaseUrl = ""
        )

        val dlJob = launch(Dispatchers.IO) {
            updater.downloadUpdate(info = info, githubToken = "")
        }

        // Feed initial ZIP magic chunk so downloadUpdate enters Downloading state and writes .part
        pipedOut.write(byteArrayOf(0x50, 0x4B, 0x03, 0x04) + ByteArray(4096))
        pipedOut.flush()
        var spins = 0
        while (spins < 100) {
            val st = updater.state.value
            if (st is UpdateDownloadState.Downloading && st.bytesRead > 0L) {
                streamingStarted.countDown()
                break
            }
            Thread.sleep(15L)
            spins++
        }
        assertTrue("Expected updater to enter Downloading state", streamingStarted.await(1, TimeUnit.SECONDS))
        assertFalse("Stale prior APK must be purged before new download", staleApk.exists())
        assertFalse("Stale prior .part file must be purged before new download", stalePart.exists())

        // Cancel coroutine mid-download -> must reset state to Idle and delete partial .part file
        dlJob.cancel()
        runCatching { pipedOut.close() }
        dlJob.join()

        assertEquals(
            "Cancelling downloadUpdate must reset state back to Idle instead of remaining stuck in Downloading",
            UpdateDownloadState.Idle,
            updater.state.value
        )
        assertFalse(File(updatesDir, "PureStream-v1.2.0-arm64-v8a.apk.part").exists())

        // Oversized (> 2 MiB) GitHub Release JSON response must be rejected cleanly by readUtf8Limited
        val oversizedJson = """{"tag_name":"v9.9.9","body":"""" + "A".repeat(2 * 1024 * 1024 + 64) + """"}"""
        val oversizedClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(oversizedJson.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()
        val cappedUpdater = GithubReleaseUpdater(
            context = TestCacheContext(tempFolder.newFolder("oversized_json_cache")),
            httpClient = oversizedClient,
            currentVersionName = "1.0.0"
        )
        val oversizedRes = cappedUpdater.checkForUpdate(owner = "Kasugano-bot", repo = "stream", force = true)
        assertTrue(oversizedRes.isFailure)
        assertTrue(cappedUpdater.state.value is UpdateDownloadState.Error)
    }

    @Test
    fun `selectBestApkAsset and scoreApkAsset honor device supportedAbis and strictly exclude incompatible ABIs`() {
        fun asset(id: Long, name: String) = GithubReleaseUpdater.GithubAssetDto(
            id = id,
            name = name,
            size = 10_000_000L,
            browserDownloadUrl = "https://example.com/$name",
            url = "https://api.github.com/repos/o/r/releases/assets/$id"
        )

        val arm64 = asset(1, "PureStream-v1.5.0-arm64-v8a-release.apk")
        val armeabiV7a = asset(2, "PureStream-v1.5.0-armeabi-v7a-release.apk")
        val x8664 = asset(3, "PureStream-v1.5.0-x86_64-release.apk")
        val x86 = asset(4, "PureStream-v1.5.0-x86-release.apk")
        val riscv64 = asset(5, "PureStream-v1.5.0-riscv64-release.apk")
        val universal = asset(6, "PureStream-v1.5.0-universal-release.apk")
        val neutral = asset(7, "PureStream-v1.5.0-release.apk")

        // 1. armeabi-v7a-only device with [arm64-v8a, universal] -> picks universal, NEVER arm64-v8a
        assertEquals(
            universal.name,
            GithubReleaseUpdater.selectBestApkAsset(
                listOf(arm64, universal),
                supportedAbis = listOf("armeabi-v7a")
            )?.name
        )
        assertNull(GithubReleaseUpdater.scoreApkAsset(arm64.name, supportedAbis = listOf("armeabi-v7a")))

        // 2. armeabi-v7a-only device with [arm64-v8a, armeabi-v7a, universal] -> picks native armeabi-v7a
        assertEquals(
            armeabiV7a.name,
            GithubReleaseUpdater.selectBestApkAsset(
                listOf(arm64, armeabiV7a, universal),
                supportedAbis = listOf("armeabi-v7a")
            )?.name
        )

        // 3. x86_64 device (["x86_64", "x86"]) picks x86_64 over arm64-v8a & universal
        assertEquals(
            x8664.name,
            GithubReleaseUpdater.selectBestApkAsset(
                listOf(arm64, x8664, universal),
                supportedAbis = listOf("x86_64", "x86")
            )?.name
        )

        // 4. x86-only device (["x86"]) rejects x86_64 & arm64-v8a, picks x86 or falls back to universal
        assertNull(GithubReleaseUpdater.scoreApkAsset(x8664.name, supportedAbis = listOf("x86")))
        assertNull(GithubReleaseUpdater.scoreApkAsset(arm64.name, supportedAbis = listOf("x86")))
        assertEquals(
            x86.name,
            GithubReleaseUpdater.selectBestApkAsset(
                listOf(x8664, arm64, x86, universal),
                supportedAbis = listOf("x86")
            )?.name
        )
        assertEquals(
            universal.name,
            GithubReleaseUpdater.selectBestApkAsset(
                listOf(x8664, arm64, universal),
                supportedAbis = listOf("x86")
            )?.name
        )

        // 5. arm64-v8a device (["arm64-v8a", "armeabi-v7a"]) with [armeabi-v7a, universal] prefers universal over 32-bit secondary
        assertEquals(
            universal.name,
            GithubReleaseUpdater.selectBestApkAsset(
                listOf(armeabiV7a, universal),
                supportedAbis = listOf("arm64-v8a", "armeabi-v7a")
            )?.name
        )
        // Secondary ABI is still usable when no universal / ABI-neutral / primary split exists
        assertEquals(
            armeabiV7a.name,
            GithubReleaseUpdater.selectBestApkAsset(
                listOf(armeabiV7a),
                supportedAbis = listOf("arm64-v8a", "armeabi-v7a")
            )?.name
        )

        // 6. Release with ONLY arm64-v8a on x86_64-only device (or ONLY riscv64 on arm64-v8a device) -> null!
        assertNull(
            GithubReleaseUpdater.selectBestApkAsset(
                listOf(arm64),
                supportedAbis = listOf("x86_64")
            )
        )
        assertNull(
            GithubReleaseUpdater.selectBestApkAsset(
                listOf(riscv64),
                supportedAbis = listOf("arm64-v8a", "armeabi-v7a")
            )
        )

        // 7. Empty supportedAbis picks universal / ABI-neutral and NEVER guesses arm64-v8a
        assertEquals(
            universal.name,
            GithubReleaseUpdater.selectBestApkAsset(
                listOf(arm64, universal),
                supportedAbis = emptyList()
            )?.name
        )
        assertEquals(
            neutral.name,
            GithubReleaseUpdater.selectBestApkAsset(
                listOf(arm64, neutral),
                supportedAbis = emptyList()
            )?.name
        )
        assertNull(
            GithubReleaseUpdater.selectBestApkAsset(
                listOf(arm64),
                supportedAbis = emptyList()
            )
        )
    }

    @Test
    fun `checkForUpdate uses supportedAbisProvider separates cache by ABI and reports incompatible download cleanly`() = runBlocking {
        val multiAssetReleaseJson = """
            {
              "tag_name": "v2.0.0",
              "name": "PureStream v2.0.0",
              "draft": false,
              "prerelease": false,
              "assets": [
                {
                  "id": 1,
                  "name": "PureStream-v2.0.0-arm64-v8a-release.apk",
                  "size": 15000000,
                  "browser_download_url": "https://example.com/arm64.apk",
                  "url": "https://api.github.com/repos/o/r/releases/assets/1"
                }
              ]
            }
        """.trimIndent()

        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(multiAssetReleaseJson.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()

        var currentAbis = listOf("x86_64")
        val updater = GithubReleaseUpdater(
            context = TestCacheContext(tempFolder.newFolder("abi_provider_cache")),
            httpClient = client,
            currentVersionName = "1.0.0",
            apiBaseUrl = "https://api.github.com",
            supportedAbisProvider = { currentAbis }
        )

        // On x86_64-only device, arm64-only release has no compatible APK asset
        val x86Info = updater.checkForUpdate(owner = "o", repo = "r").getOrThrow()
        assertTrue(x86Info.hasUpdate)
        assertNull(x86Info.apkAssetName)
        assertNull(x86Info.browserDownloadUrl)

        val dlFailure = updater.downloadUpdate(x86Info)
        assertTrue(dlFailure.isFailure)
        assertTrue(dlFailure.exceptionOrNull()?.message.orEmpty().contains("架构"))

        // Switching supportedAbis misses cache key and resolves arm64-v8a cleanly
        currentAbis = listOf("arm64-v8a", "armeabi-v7a")
        val arm64Info = updater.checkForUpdate(owner = "o", repo = "r").getOrThrow()
        assertEquals("PureStream-v2.0.0-arm64-v8a-release.apk", arm64Info.apkAssetName)
    }

    @Test
    fun `selectBestApkAsset and scoreApkAsset reject non-standalone split APKs and unrecognized ABI spellings`() {
        fun asset(id: Long, name: String) = GithubReleaseUpdater.GithubAssetDto(
            id = id,
            name = name,
            size = 10_000_000L,
            browserDownloadUrl = "https://example.com/$name",
            url = "https://api.github.com/repos/o/r/releases/assets/$id"
        )

        val arm64Device = listOf("arm64-v8a", "armeabi-v7a")
        val x8664Device = listOf("x86_64", "x86")

        // 1. Exact Codex repro: ARM64 device with [split_config.arm64_v8a.apk, PureStream-v2.0.0-universal.apk]
        // MUST pick universal and NEVER pick split_config.arm64_v8a.apk!
        val splitArm64 = asset(1, "split_config.arm64_v8a.apk")
        val universal = asset(2, "PureStream-v2.0.0-universal.apk")
        assertNull(GithubReleaseUpdater.scoreApkAsset(splitArm64.name, supportedAbis = arm64Device))
        assertEquals(
            universal.name,
            GithubReleaseUpdater.selectBestApkAsset(
                listOf(splitArm64, universal),
                supportedAbis = arm64Device
            )?.name
        )

        // 2. Reject other split / config / density / bundle-base APK names
        for (nonStandalone in listOf(
            "config.arm64_v8a.apk",
            "split-xxhdpi.apk",
            "base-arm64_v8a.apk",
            "base-master.apk",
            "split-config-arm64_v8a.apk",
            "feature-chat.apk",
            "PureStream-v2.0.0-xxhdpi-release.apk"
        )) {
            assertNull(
                "Non-standalone split APK '$nonStandalone' must be rejected",
                GithubReleaseUpdater.scoreApkAsset(nonStandalone, supportedAbis = arm64Device)
            )
        }

        // 3. Unrecognized / non-Android ABI spellings MUST be rejected (NEVER treated as ABI-neutral 85!)
        for (unknownAbiApk in listOf(
            "PureStream-loongarch64.apk",
            "PureStream-armhf.apk",
            "PureStream-armel.apk",
            "PureStream-ppc64le.apk",
            "PureStream-mips64el.apk",
            "PureStream-s390x.apk",
            "PureStream-sparc64.apk",
            "PureStream-aarch32.apk",
            "PureStream-arm64-v9a.apk",
            "PureStream-x86_32.apk"
        )) {
            assertNull(
                "Unrecognized ABI APK '$unknownAbiApk' must be rejected instead of scored as ABI-neutral",
                GithubReleaseUpdater.scoreApkAsset(unknownAbiApk, supportedAbis = arm64Device)
            )
            assertNull(
                "Unrecognized ABI APK '$unknownAbiApk' must be rejected on x86_64 too",
                GithubReleaseUpdater.scoreApkAsset(unknownAbiApk, supportedAbis = x8664Device)
            )
        }

        // 4. Compact known ABI spellings (arm64v8, armv8a, armv7a, x8664) map cleanly to canonical ABIs
        assertNotNull(GithubReleaseUpdater.scoreApkAsset("PureStream-arm64v8.apk", supportedAbis = arm64Device))
        assertNull(GithubReleaseUpdater.scoreApkAsset("PureStream-arm64v8.apk", supportedAbis = x8664Device))
        assertNotNull(GithubReleaseUpdater.scoreApkAsset("PureStream-armv8a.apk", supportedAbis = arm64Device))
        assertNull(GithubReleaseUpdater.scoreApkAsset("PureStream-armv8a.apk", supportedAbis = x8664Device))
        assertNotNull(GithubReleaseUpdater.scoreApkAsset("PureStream-armv7a.apk", supportedAbis = listOf("armeabi-v7a")))
        assertNull(GithubReleaseUpdater.scoreApkAsset("PureStream-armv7a.apk", supportedAbis = x8664Device))
        assertNotNull(GithubReleaseUpdater.scoreApkAsset("PureStream-x8664.apk", supportedAbis = x8664Device))
        assertNull(GithubReleaseUpdater.scoreApkAsset("PureStream-x8664.apk", supportedAbis = arm64Device))

        // Normal prerelease names like alpha/beta/rc remain unaffected
        assertNotNull(GithubReleaseUpdater.scoreApkAsset("PureStream-v2.0.0-alpha.1-release.apk", supportedAbis = arm64Device))
        assertNotNull(GithubReleaseUpdater.scoreApkAsset("PureStream-v2.0.0-arm64-release.apk", supportedAbis = arm64Device))
    }

    @Test
    fun `validateApkArchive and downloadUpdate reject incompatible native lib ABIs and missing AndroidManifest`() = runBlocking {
        // 1. Real ZIP with AndroidManifest.xml + lib/arm64-v8a/libfoo.so
        val arm64OnlyApk = tempFolder.newFile("arm64_only.apk").apply {
            writeBytes(buildMinimalApkZipBytes(includeManifest = true, nativeAbis = listOf("arm64-v8a")))
        }
        assertNull(GithubReleaseUpdater.validateApkArchive(arm64OnlyApk, supportedAbis = listOf("arm64-v8a")))
        val mismatchErr = GithubReleaseUpdater.validateApkArchive(arm64OnlyApk, supportedAbis = listOf("x86_64"))
        assertNotNull("Expected ABI mismatch error on x86_64-only device", mismatchErr)
        assertTrue(mismatchErr!!.contains("arm64-v8a"))

        // 2. Real ZIP missing AndroidManifest.xml -> rejected on all devices
        val noManifestApk = tempFolder.newFile("no_manifest.apk").apply {
            writeBytes(buildMinimalApkZipBytes(includeManifest = false, nativeAbis = listOf("arm64-v8a")))
        }
        val manifestErr = GithubReleaseUpdater.validateApkArchive(noManifestApk, supportedAbis = listOf("arm64-v8a"))
        assertNotNull(manifestErr)
        assertTrue(manifestErr!!.contains("AndroidManifest.xml"))

        // 3. Universal / pure-DEX ZIP APKs pass on any device
        val universalApk = tempFolder.newFile("universal.apk").apply {
            writeBytes(buildMinimalApkZipBytes(includeManifest = true, nativeAbis = listOf("arm64-v8a", "x86_64")))
        }
        val pureDexApk = tempFolder.newFile("pure_dex.apk").apply {
            writeBytes(buildMinimalApkZipBytes(includeManifest = true, nativeAbis = emptyList()))
        }
        assertNull(GithubReleaseUpdater.validateApkArchive(universalApk, supportedAbis = listOf("x86_64")))
        assertNull(GithubReleaseUpdater.validateApkArchive(pureDexApk, supportedAbis = listOf("x86_64")))

        // 4. End-to-end downloadUpdate rejects mismatched native ABI APK before emitting ReadyToInstall
        val arm64Bytes = arm64OnlyApk.readBytes()
        val mismatchClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(arm64Bytes.toResponseBody("application/vnd.android.package-archive".toMediaType()))
                    .build()
            }
            .build()
        val cacheDir = tempFolder.newFolder("mismatch_zip_cache")
        val x86Updater = GithubReleaseUpdater(
            context = TestCacheContext(cacheDir),
            httpClient = mismatchClient,
            currentVersionName = "1.0.0",
            supportedAbisProvider = { listOf("x86_64") }
        )
        val info = io.github.kasuganobot.stream.core.model.ReleaseUpdateInfo(
            currentVersionName = "1.0.0",
            latestTagName = "v2.0.0",
            latestVersionName = "2.0.0",
            hasUpdate = true,
            releaseTitle = "v2.0.0",
            releaseNotes = "",
            publishedAt = "",
            apkAssetName = "PureStream-v2.0.0-release.apk",
            apkSizeBytes = arm64Bytes.size.toLong(),
            browserDownloadUrl = "https://github.com/Kasugano-bot/stream/releases/download/v2.0.0/app.apk",
            apiAssetUrl = null,
            htmlReleaseUrl = "https://github.com/Kasugano-bot/stream/releases/tag/v2.0.0"
        )
        val dlRes = x86Updater.downloadUpdate(info)
        assertTrue("downloadUpdate must reject mismatched APK archive", dlRes.isFailure)
        assertTrue(x86Updater.state.value is UpdateDownloadState.Error)
        assertFalse(File(cacheDir, "updates/PureStream-v2.0.0-release.apk").exists())
    }
}
