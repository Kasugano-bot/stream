package io.github.kasuganobot.stream.updater

import android.content.Context
import android.content.Intent
import android.content.res.Resources
import android.os.Build
import android.os.ext.SdkExtensions
import android.provider.Settings
import androidx.annotation.RequiresApi
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import io.github.kasuganobot.stream.BuildConfig
import io.github.kasuganobot.stream.core.model.ReleaseApkCandidate
import io.github.kasuganobot.stream.core.model.ReleaseUpdateInfo
import io.github.kasuganobot.stream.core.network.NetworkClientFactory
import io.github.kasuganobot.stream.core.network.readUtf8Limited
import io.github.kasuganobot.stream.core.network.useCancellable
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request

class GithubReleaseUpdater internal constructor(
    private val context: Context,
    private val httpClient: OkHttpClient,
    private val currentVersionName: String = BuildConfig.VERSION_NAME,
    private val apiBaseUrl: String = DEFAULT_GITHUB_API_BASE_URL,
    private val monotonicClockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val supportedAbisProvider: () -> List<String> = { deviceSupportedAbis() },
    private val deviceSdkIntProvider: () -> Int = { deviceApiLevel() },
    private val deviceSdkCodenameProvider: () -> String = { deviceSdkCodename() },
    private val deviceActiveCodenamesProvider: (() -> Set<String>)? = null,
    private val deviceExtensionVersionProvider: (Int) -> Int? = { deviceExtensionVersion(it) },
    private val deviceResourcesSdkIntProvider: (() -> Int)? = null
) {

    @JvmOverloads
    constructor(
        context: Context,
        httpClient: OkHttpClient = NetworkClientFactory.apiClient,
        monotonicClockMs: () -> Long = { System.nanoTime() / 1_000_000L }
    ) : this(
        context = context,
        httpClient = httpClient,
        currentVersionName = BuildConfig.VERSION_NAME,
        apiBaseUrl = DEFAULT_GITHUB_API_BASE_URL,
        monotonicClockMs = monotonicClockMs,
        supportedAbisProvider = { deviceSupportedAbis() },
        deviceSdkIntProvider = { deviceApiLevel() },
        deviceSdkCodenameProvider = { deviceSdkCodename() },
        deviceActiveCodenamesProvider = { deviceActiveCodenames() },
        deviceExtensionVersionProvider = { deviceExtensionVersion(it) },
        deviceResourcesSdkIntProvider = { deviceResourcesSdkInt() }
    )

    private data class CheckCacheKey(
        val owner: String,
        val repo: String,
        val githubToken: String,
        val currentVersionName: String,
        val supportedAbis: List<String>
    )

    private data class CachedCheckEntry(
        val info: ReleaseUpdateInfo,
        val cachedAtMs: Long
    )

    private val checkCacheLock = Any()
    private val checkCache = object : LinkedHashMap<CheckCacheKey, CachedCheckEntry>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<CheckCacheKey, CachedCheckEntry>?): Boolean {
            return size > MAX_CHECK_CACHE_ENTRIES
        }
    }

    private val _state = MutableStateFlow<UpdateDownloadState>(UpdateDownloadState.Idle)
    val state: StateFlow<UpdateDownloadState> = _state.asStateFlow()

    // A second tap can arrive before Compose renders the loading state. Never let a
    // duplicate download purge or replace the first download's in-flight .part file.
    private val operation = Mutex()

    private suspend fun <T> runExclusive(block: suspend () -> Result<T>): Result<T> {
        if (!operation.tryLock()) return Result.failure(IllegalStateException("更新任务正在进行中"))
        return try {
            block()
        } finally {
            operation.unlock()
        }
    }

    fun resetState() {
        _state.value = UpdateDownloadState.Idle
    }

    private fun applyCheckSuccessState(info: ReleaseUpdateInfo) {
        if (info.hasUpdate) {
            _state.value = UpdateDownloadState.Available(info)
        } else {
            _state.value = UpdateDownloadState.UpToDate(
                info.latestVersionName.ifBlank { currentVersionName }
            )
        }
    }

    private fun cacheCheckSuccess(key: CheckCacheKey, info: ReleaseUpdateInfo) {
        synchronized(checkCacheLock) {
            checkCache[key] = CachedCheckEntry(
                info = info,
                cachedAtMs = monotonicClockMs()
            )
        }
    }

    /**
     * Checks GitHub Releases for a newer APK build.
     *
     * Supports both Public repositories (zero token required) and Private repositories
     * (via optional read-only Fine-Grained Personal Access Token with Contents: Read-only).
     * Caches successful [ReleaseUpdateInfo] snapshots for [CHECK_CACHE_TTL_MS] (`60s`) when
     * `force == false` and aborts underlying OkHttp sockets immediately on coroutine cancellation.
     */
    suspend fun checkForUpdate(
        owner: String = BuildConfig.GITHUB_OWNER,
        repo: String = BuildConfig.GITHUB_REPO,
        githubToken: String = "",
        force: Boolean = false
    ): Result<ReleaseUpdateInfo> = runExclusive {
        checkRelease(owner, repo, githubToken, force)
    }

    private suspend fun checkRelease(
        owner: String,
        repo: String,
        githubToken: String,
        force: Boolean
    ): Result<ReleaseUpdateInfo> {
        val cleanOwner = owner.trim()
        val cleanRepo = repo.trim()
        val cleanToken = githubToken.trim()

        if (cleanOwner.isEmpty() || cleanRepo.isEmpty()) {
            val msg = "GitHub 仓库 Owner 或 Repo 不能为空"
            _state.value = UpdateDownloadState.Error(msg, isPrivateOrNotFound = false)
            return Result.failure(IllegalArgumentException(msg))
        }

        val supportedAbis = normalizeSupportedAbis(supportedAbisProvider())
        val cacheKey = CheckCacheKey(
            owner = cleanOwner,
            repo = cleanRepo,
            githubToken = cleanToken,
            currentVersionName = currentVersionName,
            supportedAbis = supportedAbis
        )

        if (!force) {
            val cached = synchronized(checkCacheLock) {
                val entry = checkCache[cacheKey]
                if (entry != null) {
                    val ageMs = monotonicClockMs() - entry.cachedAtMs
                    if (ageMs in 0L until CHECK_CACHE_TTL_MS) {
                        entry.info
                    } else {
                        checkCache.remove(cacheKey)
                        null
                    }
                } else {
                    null
                }
            }
            if (cached != null) {
                applyCheckSuccessState(cached)
                return Result.success(cached)
            }
        }

        _state.value = UpdateDownloadState.Checking

        return withContext(Dispatchers.IO) {
            try {
                val base = apiBaseUrl.trimEnd('/')
                val latestUrl = "$base/repos/$cleanOwner/$cleanRepo/releases/latest"
                val latestResponse = executeApiGet(latestUrl, cleanToken)

                val latest = if (latestResponse.code == 200) parseSingleRelease(latestResponse.body) else null
                val selectedRelease: GithubReleaseDto? = when {
                    latest != null && !latest.isTvOnly() -> latest.takeUnless { it.draft }
                    latestResponse.code == 404 || latest != null -> {
                        // A custom repository may mark TV as latest or publish only prereleases.
                        // Keep each JSON response small and only page past TV-only batches.
                        val listUrl = "$base/repos/$cleanOwner/$cleanRepo/releases?per_page=5"
                        var listResponse = executeApiGet(listUrl, cleanToken)
                        var page = 1
                        var releases = emptyList<GithubReleaseDto>()
                        while (listResponse.code == 200) {
                            releases = parseReleaseList(listResponse.body)
                            if (releases.size < 5 || releases.any { !it.isTvOnly() && !it.draft }) break
                            // Do not cache a false "up to date" on an unbounded or repeating feed.
                            if (page == 5) throw IOException("最近的发布中没有手机版，请确认更新仓库")
                            page++
                            listResponse = executeApiGet("$listUrl&page=$page", cleanToken)
                        }
                        when (listResponse.code) {
                            200 -> selectNewestRelease(releases)
                            404 -> {
                                val hint = buildNotFoundOrPrivateHint(
                                    owner = cleanOwner,
                                    repo = cleanRepo,
                                    hasToken = cleanToken.isNotEmpty()
                                )
                                _state.value = UpdateDownloadState.Error(
                                    message = hint,
                                    isPrivateOrNotFound = true
                                )
                                return@withContext Result.failure(IOException(hint))
                            }
                            else -> {
                                val err = mapHttpErrorState(
                                    code = listResponse.code,
                                    rateLimitRemaining = listResponse.rateLimitRemaining,
                                    owner = cleanOwner,
                                    repo = cleanRepo,
                                    hasToken = cleanToken.isNotEmpty()
                                )
                                _state.value = err
                                return@withContext Result.failure(IOException(err.message))
                            }
                        }
                    }
                    else -> {
                        val err = mapHttpErrorState(
                            code = latestResponse.code,
                            rateLimitRemaining = latestResponse.rateLimitRemaining,
                            owner = cleanOwner,
                            repo = cleanRepo,
                            hasToken = cleanToken.isNotEmpty()
                        )
                        _state.value = err
                        return@withContext Result.failure(IOException(err.message))
                    }
                }

                if (selectedRelease == null) {
                    val normalizedCurrent = VersionComparator.normalizeVersion(currentVersionName)
                        .ifBlank { currentVersionName }
                    val upToDateInfo = ReleaseUpdateInfo(
                        currentVersionName = currentVersionName,
                        latestTagName = currentVersionName,
                        latestVersionName = normalizedCurrent,
                        hasUpdate = false,
                        releaseTitle = currentVersionName,
                        releaseNotes = "",
                        publishedAt = "",
                        apkAssetName = null,
                        apkSizeBytes = 0L,
                        browserDownloadUrl = null,
                        apiAssetUrl = null,
                        htmlReleaseUrl = "https://github.com/$cleanOwner/$cleanRepo/releases"
                    )
                    cacheCheckSuccess(cacheKey, upToDateInfo)
                    _state.value = UpdateDownloadState.UpToDate(normalizedCurrent)
                    return@withContext Result.success(upToDateInfo)
                }

                val info = toReleaseUpdateInfo(
                    release = selectedRelease,
                    currentVersion = currentVersionName,
                    fallbackHtmlUrl = "https://github.com/$cleanOwner/$cleanRepo/releases",
                    supportedAbis = supportedAbis
                )
                cacheCheckSuccess(cacheKey, info)
                applyCheckSuccessState(info)
                Result.success(info)
            } catch (ce: CancellationException) {
                _state.compareAndSet(UpdateDownloadState.Checking, UpdateDownloadState.Idle)
                throw ce
            } catch (e: Exception) {
                val msg = "检查更新失败：${e.message ?: e.javaClass.simpleName}"
                _state.value = UpdateDownloadState.Error(msg, isPrivateOrNotFound = false)
                Result.failure(e)
            }
        }
    }

    private data class ResolvedDownloadCandidate(
        val candidate: ReleaseApkCandidate,
        val downloadUrl: String,
        val useAuthenticatedApiAsset: Boolean
    )

    private fun buildOrderedDownloadCandidates(
        info: ReleaseUpdateInfo,
        cleanToken: String
    ): List<ResolvedDownloadCandidate> {
        val rawCandidates = ArrayList<ReleaseApkCandidate>(1 + info.fallbackApkCandidates.size)
        val hasPrimary = !info.apkAssetName.isNullOrBlank() ||
            !info.browserDownloadUrl.isNullOrBlank() ||
            !info.apiAssetUrl.isNullOrBlank()
        if (hasPrimary) {
            rawCandidates.add(
                ReleaseApkCandidate(
                    apkAssetName = info.apkAssetName.orEmpty(),
                    apkSizeBytes = info.apkSizeBytes,
                    browserDownloadUrl = info.browserDownloadUrl?.takeIf { it.isNotBlank() },
                    apiAssetUrl = info.apiAssetUrl?.takeIf { it.isNotBlank() }
                )
            )
        }
        rawCandidates.addAll(info.fallbackApkCandidates)

        val deduped = ArrayList<ResolvedDownloadCandidate>(rawCandidates.size)
        val seenKeys = HashSet<String>(rawCandidates.size)
        for (candidate in rawCandidates) {
            if (tvAsset.containsMatchIn(candidate.apkAssetName)) continue
            val apiUrl = candidate.apiAssetUrl?.takeIf { it.isNotBlank() }
            val useAuthApi = cleanToken.isNotEmpty() && apiUrl != null
            val resolvedUrl = if (useAuthApi) {
                apiUrl
            } else {
                candidate.browserDownloadUrl?.takeIf { it.isNotBlank() } ?: apiUrl
            } ?: continue

            val dedupeKey = "${candidate.apkAssetName.trim().lowercase(Locale.ROOT)}|$resolvedUrl"
            if (seenKeys.add(dedupeKey)) {
                deduped.add(
                    ResolvedDownloadCandidate(
                        candidate = candidate,
                        downloadUrl = resolvedUrl,
                        useAuthenticatedApiAsset = useAuthApi
                    )
                )
            }
        }
        return deduped
    }

    /**
     * Downloads the release APK into `cacheDir/updates/<apkAssetName>`, validates its ZIP/APK archive
     * and binary `AndroidManifest.xml` standalone metadata, and automatically falls back across ordered
     * compatible candidates (e.g., from a disguised split APK to a universal APK) if earlier candidates
     * fail validation.
     *
     * Private + Public Repo Compatibility:
     * - When `githubToken.isNotBlank()` and `apiAssetUrl != null`: requests `apiAssetUrl`
     *   with `Authorization: Bearer <token>` and `Accept: application/octet-stream` (OkHttp automatically
     *   follows GitHub's 302 redirect to `objects.githubusercontent.com` while stripping `Authorization`
     *   across hosts!).
     * - When `githubToken.isBlank()`: downloads directly from `browserDownloadUrl`.
     */
    @RequiresApi(26)
    suspend fun downloadUpdate(
        info: ReleaseUpdateInfo,
        githubToken: String = ""
    ): Result<File> = runExclusive {
        downloadRelease(info, githubToken)
    }

    private class UpdateStorageException(cause: Throwable) :
        IOException("无法保存更新包，请检查设备存储空间后重试", cause)

    // Only local operations belong in this guard. Network read errors can still use a fallback APK.
    private inline fun <T> localFileOperation(operation: () -> T): T = try {
        operation()
    } catch (err: IOException) {
        throw UpdateStorageException(err)
    } catch (err: SecurityException) {
        throw UpdateStorageException(err)
    }

    @RequiresApi(26)
    private suspend fun downloadRelease(info: ReleaseUpdateInfo, githubToken: String): Result<File> {
        val cleanToken = githubToken.trim()
        val orderedCandidates = buildOrderedDownloadCandidates(info, cleanToken)

        if (orderedCandidates.isEmpty()) {
            val msg = if (info.apkAssetName.isNullOrBlank()) {
                "当前 Release 未提供可下载或适配当前设备架构的 APK 安装包资产"
            } else {
                "当前 Release 未提供可下载的 APK 安装包资产"
            }
            _state.value = UpdateDownloadState.Error(msg, isPrivateOrNotFound = false)
            return Result.failure(IllegalStateException(msg))
        }

        val updatesDir = File(context.cacheDir, UPDATES_CACHE_SUBDIR)

        return withContext(Dispatchers.IO) {
            var currentTempFile: File? = null
            try {
                if (!updatesDir.isDirectory && !updatesDir.mkdirs() && !updatesDir.isDirectory) {
                    throw IOException("无法创建更新缓存目录，请检查设备存储空间后重试")
                }
                purgeStaleUpdateFiles(updatesDir)

                val downloadClient = httpClient.newBuilder()
                    .readTimeout(60, TimeUnit.SECONDS)
                    .followRedirects(true)
                    .followSslRedirects(true)
                    .build()

                val supportedAbis = exactSupportedAbis(supportedAbisProvider())
                val deviceSdkInt = deviceSdkIntProvider()
                val deviceSdkCodename = deviceSdkCodenameProvider()
                val deviceActiveCodenames = deviceActiveCodenamesProvider?.invoke()
                    ?: activeCodenamesFromSingleCodename(deviceSdkCodename)
                val deviceResourcesSdkInt = deviceResourcesSdkIntProvider?.invoke()
                    ?: computeResourcesSdkInt(deviceSdkInt, deviceActiveCodenames)
                var lastErrorMessage: String? = null
                var lastErrorIsPrivateOrNotFound = false
                var lastException: Exception? = null

                for ((index, resolved) in orderedCandidates.withIndex()) {
                    coroutineContext.ensureActive()
                    lastException = null
                    val candidate = resolved.candidate
                    val hasMoreCandidates = index + 1 < orderedCandidates.size
                    val candidateInfo = if (index == 0) {
                        info
                    } else {
                        info.copy(
                            apkAssetName = candidate.apkAssetName.ifBlank { info.apkAssetName },
                            apkSizeBytes = candidate.apkSizeBytes,
                            browserDownloadUrl = candidate.browserDownloadUrl,
                            apiAssetUrl = candidate.apiAssetUrl
                        )
                    }

                    val safeAssetName = sanitizeApkFileName(
                        candidate.apkAssetName.ifBlank { info.apkAssetName }
                    )
                    val targetFile = File(updatesDir, safeAssetName)
                    val tempFile = File(updatesDir, "$safeAssetName.part")
                    currentTempFile = tempFile
                    if (tempFile.exists() && !tempFile.delete()) {
                        throw IOException("无法清理未完成的更新包，请检查设备存储空间后重试")
                    }

                    val initialTotal = candidate.apkSizeBytes.coerceAtLeast(0L)
                    _state.value = UpdateDownloadState.Downloading(
                        info = candidateInfo,
                        bytesRead = 0L,
                        totalBytes = initialTotal,
                        progress = 0f
                    )

                    val requestBuilder = Request.Builder()
                        .url(resolved.downloadUrl)
                        .get()
                        .header("User-Agent", "PureStream-Android/$currentVersionName")
                        .header("Accept", "application/octet-stream")

                    if (resolved.useAuthenticatedApiAsset) {
                        requestBuilder
                            .header("Authorization", "Bearer $cleanToken")
                            .header("X-GitHub-Api-Version", GITHUB_API_VERSION)
                    }

                    val candidateFailure: Pair<String, Boolean>? = try {
                        downloadClient.newCall(requestBuilder.build()).useCancellable { response ->
                            if (!response.isSuccessful) {
                                val isAuthOrNotFound =
                                    response.code == 401 || response.code == 403 || response.code == 404
                                val msg = if (isAuthOrNotFound && cleanToken.isEmpty()) {
                                    "APK 下载失败（HTTP ${response.code}）：若仓库为私有（Private），请在更新设置中配置只读 GitHub Token。"
                                } else {
                                    "APK 下载失败（HTTP ${response.code} ${response.message}）"
                                }
                                // Auth failures (401/403) apply to the whole repository; abort immediately.
                                if (response.code == 401 || response.code == 403) {
                                    _state.value = UpdateDownloadState.Error(
                                        message = msg,
                                        isPrivateOrNotFound = true
                                    )
                                    return@withContext Result.failure(IOException(msg))
                                }
                                return@useCancellable msg to isAuthOrNotFound
                            }

                            val body = response.body
                            val contentLength = body.contentLength()
                            val totalBytes = when {
                                contentLength > 0L -> contentLength
                                candidate.apkSizeBytes > 0L -> candidate.apkSizeBytes
                                else -> -1L
                            }

                            var bytesRead = 0L
                            var lastEmittedBytes = 0L
                            var lastEmitTimeMs = monotonicClockMs() - PROGRESS_INTERVAL_MS

                            body.byteStream().use { input ->
                                val output = localFileOperation { FileOutputStream(tempFile) }
                                try {
                                    val buffer = ByteArray(DOWNLOAD_BUFFER_BYTES)
                                    while (true) {
                                        coroutineContext.ensureActive()
                                        val read = input.read(buffer)
                                        if (read < 0) break
                                        if (read == 0) continue

                                        localFileOperation { output.write(buffer, 0, read) }
                                        bytesRead += read

                                        val now = monotonicClockMs()
                                        if (bytesRead - lastEmittedBytes >= PROGRESS_STEP_BYTES ||
                                            now - lastEmitTimeMs >= PROGRESS_INTERVAL_MS
                                        ) {
                                            lastEmittedBytes = bytesRead
                                            lastEmitTimeMs = now
                                            val progress = if (totalBytes > 0L) {
                                                (bytesRead.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
                                            } else {
                                                0f
                                            }
                                            _state.value = UpdateDownloadState.Downloading(
                                                info = candidateInfo,
                                                bytesRead = bytesRead,
                                                totalBytes = if (totalBytes > 0L) maxOf(totalBytes, bytesRead) else -1L,
                                                progress = progress
                                            )
                                        }
                                    }
                                    localFileOperation { output.flush() }
                                } finally {
                                    localFileOperation { output.close() }
                                }
                            }

                            coroutineContext.ensureActive()
                            if (contentLength > 0L && bytesRead < contentLength) {
                                tempFile.delete()
                                return@useCancellable "APK 下载不完整：仅接收 $bytesRead / $contentLength 字节" to false
                            }

                            if (!isValidApkFile(tempFile)) {
                                tempFile.delete()
                                return@useCancellable "下载文件校验失败：文件为空或不是有效的 APK 安装包（ZIP Magic 校验未通过）" to false
                            }

                            val archiveError = validateApkArchive(
                                file = tempFile,
                                supportedAbis = supportedAbis,
                                deviceSdkInt = deviceSdkInt,
                                deviceSdkCodename = deviceSdkCodename,
                                deviceActiveCodenames = deviceActiveCodenames,
                                deviceExtensionVersion = deviceExtensionVersionProvider,
                                deviceResourcesSdkInt = deviceResourcesSdkInt,
                                expectedPackage = context.packageName
                            )
                            if (archiveError != null) {
                                tempFile.delete()
                                return@useCancellable archiveError to false
                            }

                            coroutineContext.ensureActive()
                            localFileOperation {
                                // The files share a directory. Never expose a partially copied APK.
                                Files.move(tempFile.toPath(), targetFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
                            }
                            currentTempFile = null

                            val finalBytes = targetFile.length()
                            _state.value = UpdateDownloadState.Downloading(
                                info = candidateInfo,
                                bytesRead = finalBytes,
                                totalBytes = finalBytes,
                                progress = 1f
                            )
                            _state.value = UpdateDownloadState.ReadyToInstall(
                                info = candidateInfo,
                                apkFile = targetFile
                            )
                            return@withContext Result.success(targetFile)
                        }
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (e: UpdateStorageException) {
                        throw e
                    } catch (e: Exception) {
                        tempFile.delete()
                        if (!hasMoreCandidates) {
                            throw e
                        }
                        lastException = e
                        ("下载更新失败：${e.message ?: e.javaClass.simpleName}") to false
                    }

                    tempFile.delete()
                    currentTempFile = null
                    if (candidateFailure != null) {
                        lastErrorMessage = candidateFailure.first
                        lastErrorIsPrivateOrNotFound = candidateFailure.second
                        if (hasMoreCandidates) {
                            continue
                        }
                    }
                }

                val finalMsg = lastErrorMessage ?: "下载更新失败：所有候选 APK 均未通过校验"
                _state.value = UpdateDownloadState.Error(
                    message = finalMsg,
                    isPrivateOrNotFound = lastErrorIsPrivateOrNotFound
                )
                Result.failure(lastException ?: IOException(finalMsg))
            } catch (ce: CancellationException) {
                currentTempFile?.delete()
                _state.value = UpdateDownloadState.Idle
                throw ce
            } catch (e: Exception) {
                currentTempFile?.delete()
                val msg = "下载更新失败：${e.message ?: e.javaClass.simpleName}"
                _state.value = UpdateDownloadState.Error(msg, isPrivateOrNotFound = false)
                Result.failure(e)
            }
        }
    }

    @RequiresApi(26)
    internal fun launchInstaller(apkFile: File, launch: (Intent) -> Unit) {
        try {
            if (!apkFile.isFile || apkFile.length() == 0L) {
                _state.value = UpdateDownloadState.Error("安装包缓存已清理，请重新检查并下载更新")
                return
            }
            launch(installApk(apkFile))
        } catch (_: android.content.ActivityNotFoundException) {
            _state.value = UpdateDownloadState.Error("未找到系统安装程序，请检查设备设置")
        } catch (_: SecurityException) {
            _state.value = UpdateDownloadState.Error("系统限制了安装操作，请检查安装权限")
        } catch (_: IllegalArgumentException) {
            _state.value = UpdateDownloadState.Error("无法打开安装包，请重新检查并下载更新")
        }
    }

    /**
     * Builds the system APK installation `Intent` (or redirects to Unknown App Sources settings
     * if `canRequestPackageInstalls()` has not been granted yet).
     */
    @RequiresApi(26)
    fun installApk(apkFile: File): Intent {
        val packageName = context.packageName
        if (!context.packageManager.canRequestPackageInstalls()) {
            return Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                "package:$packageName".toUri()
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }

        val contentUri = FileProvider.getUriForFile(
            context,
            "$packageName.fileprovider",
            apkFile
        )
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(contentUri, APK_MIME_TYPE)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    private data class ApiResponseSnapshot(
        val code: Int,
        val body: String,
        val rateLimitRemaining: String?
    )

    private suspend fun executeApiGet(url: String, token: String): ApiResponseSnapshot {
        val reqBuilder = Request.Builder()
            .url(url)
            .get()
            .header("Accept", "application/vnd.github+json")
            .header("X-GitHub-Api-Version", GITHUB_API_VERSION)
            .header("User-Agent", "PureStream-Android/$currentVersionName")

        if (token.isNotEmpty()) {
            reqBuilder.header("Authorization", "Bearer $token")
        }

        httpClient.newCall(reqBuilder.build()).useCancellable { resp ->
            return ApiResponseSnapshot(
                code = resp.code,
                body = resp.body.readUtf8Limited(MAX_RELEASE_JSON_BYTES, "GitHub Release JSON"),
                rateLimitRemaining = resp.header("X-RateLimit-Remaining")
            )
        }
    }

    @Serializable
    internal data class GithubReleaseDto(
        @SerialName("tag_name")
        val tagName: String = "",
        val name: String? = null,
        val body: String? = null,
        val draft: Boolean = false,
        val prerelease: Boolean = false,
        @SerialName("published_at")
        val publishedAt: String? = null,
        @SerialName("html_url")
        val htmlUrl: String? = null,
        val assets: List<GithubAssetDto> = emptyList()
    )

    @Serializable
    internal data class GithubAssetDto(
        val id: Long = 0L,
        val name: String = "",
        val size: Long = 0L,
        @SerialName("content_type")
        val contentType: String? = null,
        @SerialName("browser_download_url")
        val browserDownloadUrl: String? = null,
        val url: String? = null
    )

    internal data class BinaryManifestInspection(
        val error: String?,
        val packageName: String? = null,
        val isDebuggable: Boolean = false,
        val minSdkVersion: Int = 1,
        val minSdkCodename: String? = null,
        val targetSdkVersion: Int? = null,
        val targetSdkCodename: String? = null,
        val maxSdkVersion: Int? = null,
        val requiredExtensionSdks: Map<Int, Int> = emptyMap(),
        val extensionSdkError: String? = null
    ) {
        /**
         * Effective `targetSdkVersion` matching AOSP `ApkLiteParseUtils` / `ParsingPackageUtils`:
         * - Preview codename `targetSdkVersion` (or omitted `targetSdkVersion` paired with a
         *   preview codename `minSdkVersion`) corresponds to `CUR_DEVELOPMENT` (`10000`) and is
         *   validated via [matchAospPreviewCodename].
         * - Otherwise preserves explicit numeric `targetSdkVersion` verbatim (including `0` and
         *   negative values like `-1`, matching `sa.getInt(..., minSdkVersion)`), falling back to
         *   `minSdkVersion` only when `android:targetSdkVersion` is genuinely omitted (`null`),
         *   and `1` when `<uses-sdk>` is absent.
         */
        val effectiveTargetSdkVersion: Int
            get() = when {
                targetSdkCodename != null -> CUR_DEVELOPMENT_SDK_INT
                targetSdkVersion == null && minSdkCodename != null -> CUR_DEVELOPMENT_SDK_INT
                else -> targetSdkVersion ?: minSdkVersion
            }
    }

    internal data class ZipEntryStorageLayout(
        val centralMethod: Int,
        val localMethod: Int,
        val dataOffset: Long,
        val compressedSize: Long,
        val uncompressedSize: Long,
        val error: String? = null
    )

    private data class MatchedCdEntry(
        val gpFlag: Int,
        val cdMethod: Int,
        val crc32: Long,
        val compressedSize: Long,
        val uncompressedSize: Long,
        val localHeaderOffset: Long,
        val diskStart: Int
    )

    companion object {
        const val DEFAULT_GITHUB_API_BASE_URL = "https://api.github.com"
        const val UPDATES_CACHE_SUBDIR = "updates"
        const val DEFAULT_APK_FILE_NAME = "PureStream-update.apk"
        const val APK_MIME_TYPE = "application/vnd.android.package-archive"
        internal const val CHECK_CACHE_TTL_MS = 60_000L
        private const val MAX_CHECK_CACHE_ENTRIES = 16
        private const val GITHUB_API_VERSION = "2022-11-28"

        private const val DOWNLOAD_BUFFER_BYTES = 32 * 1024
        private const val PROGRESS_STEP_BYTES = 64 * 1024L
        private const val PROGRESS_INTERVAL_MS = 50L
        private const val MAX_RELEASE_JSON_BYTES = 2 * 1024 * 1024
        private const val MAX_MANIFEST_XML_BYTES = 4 * 1024 * 1024
        private const val MAX_RESOURCES_ARSC_BYTES = 16 * 1024 * 1024
        private const val MAX_RESOURCE_REF_DEPTH = 20
        // Matches AOSP FrameworkParsingPackageUtils.MAX_FILE_NAME_SIZE (223 ASCII chars/bytes)
        internal const val MAX_ANDROID_PACKAGE_NAME_LENGTH: Int = 223

        // Matches app/build.gradle.kts minSdk = 28; used only when Build.VERSION.SDK_INT == 0 (plain JVM tests)
        private const val APP_MIN_SDK_FALLBACK = 28
        // Matches AOSP Build.VERSION_CODES.CUR_DEVELOPMENT
        private const val CUR_DEVELOPMENT_SDK_INT = 10_000

        // Android Binary XML (AXML) & Resource Table (resources.arsc) constants from AOSP ResourceTypes.h / android.R.attr
        private const val RES_STRING_POOL_TYPE = 0x0001
        private const val RES_TABLE_TYPE = 0x0002
        private const val RES_XML_TYPE = 0x0003
        private const val RES_XML_RESOURCE_MAP_TYPE = 0x0180
        private const val RES_XML_START_ELEMENT_TYPE = 0x0102
        private const val RES_XML_END_ELEMENT_TYPE = 0x0103
        private const val RES_TABLE_PACKAGE_TYPE = 0x0200
        private const val RES_TABLE_TYPE_TYPE = 0x0201
        private const val RES_TABLE_ENTRY_FLAG_COMPLEX = 0x0001
        private const val RES_TABLE_ENTRY_FLAG_COMPACT = 0x0008
        private const val RES_TABLE_TYPE_FLAG_SPARSE = 0x01
        private const val RES_TABLE_TYPE_FLAG_OFFSET16 = 0x02
        private const val RES_CONFIG_DENSITY_MEDIUM = 160
        private const val RES_CONFIG_DENSITY_ANY = 0xFFFE
        private const val RES_CONFIG_MASK_INPUT_FLAGS = 0x0F
        private const val RES_CONFIG_MASK_UI_MODE = 0x3F
        private const val RES_CONFIG_MASK_SCREEN_ROUND = 0x03
        private const val RES_CONFIG_MASK_COLOR_MODE = 0x0F
        private const val RES_CONFIG_STRUCT_SIZE = 64
        private const val STRING_POOL_UTF8_FLAG = 1 shl 8
        private const val AXML_TYPE_NULL = 0x00
        private const val AXML_TYPE_REFERENCE = 0x01
        private const val AXML_TYPE_STRING = 0x03
        private const val AXML_TYPE_INT_DEC = 0x10
        private const val AXML_TYPE_INT_HEX = 0x11
        private const val AXML_TYPE_INT_BOOLEAN = 0x12
        private const val MAX_AXML_STRINGS = 1_000_000
        private const val ANDROID_XML_NAMESPACE = "http://schemas.android.com/apk/res/android"
        private const val ATTR_RES_ID_DEBUGGABLE = 0x0101000f
        private const val ATTR_RES_ID_MIN_SDK_VERSION = 0x0101020c
        private const val ATTR_RES_ID_TARGET_SDK_VERSION = 0x01010270
        private const val ATTR_RES_ID_MAX_SDK_VERSION = 0x01010271
        private const val ATTR_RES_ID_IS_FEATURE_SPLIT = 0x0101055b
        private const val ATTR_RES_ID_IS_SPLIT_REQUIRED = 0x01010591
        private const val ATTR_RES_ID_EXTENSION_SDK_VERSION = 0x01010610
        private const val ATTR_RES_ID_MIN_EXTENSION_VERSION = 0x01010611
        private const val ATTR_RES_ID_REQUIRED_SPLIT_TYPES = 0x0101064e
        // Matches AOSP libs/androidfw/ApkParsing.cpp ValidLibraryPathLastSlash:
        // "lib/" (4) + 2 + "/lib" (4) + 1 + ".so" (3) = 14 bytes minimum full ZIP entry path length
        private const val AOSP_MIN_NATIVE_LIB_PATH_LENGTH = 14

        // ZIP binary layout constants (PKWARE APPNOTE / AOSP libziparchive / ParsingPackageUtils)
        private const val ZIP_EOCD_SIGNATURE = 0x06054b50L
        private const val ZIP_EOCD_MIN_SIZE = 22
        private const val ZIP_MAX_COMMENT_SIZE = 65_535
        private const val ZIP64_EOCD_LOCATOR_SIGNATURE = 0x07064b50L
        private const val ZIP64_EOCD_LOCATOR_SIZE = 20
        private const val ZIP64_EOCD_SIGNATURE = 0x06064b50L
        private const val ZIP64_EOCD_MIN_SIZE = 56
        private const val ZIP_CEN_SIGNATURE = 0x02014b50L
        private const val ZIP_CEN_HEADER_SIZE = 46
        private const val ZIP_LOC_SIGNATURE = 0x04034b50L
        private const val ZIP_LOC_HEADER_SIZE = 30
        private const val ZIP64_EXTRA_HEADER_ID = 0x0001
        private const val ZIP_U16_SENTINEL = 0xFFFF
        private const val ZIP_U32_SENTINEL = 0xFFFFFFFFL
        private const val ZIP_GP_FLAG_ENCRYPTED = 0x0001
        private const val ZIP_GP_FLAG_DATA_DESCRIPTOR = 0x0008
        private const val ZIP_CD_READ_BUFFER_BYTES = 32 * 1024
        private const val ANDROID_MANIFEST_ENTRY_NAME = "AndroidManifest.xml"
        private const val RESOURCES_ARSC_ENTRY_NAME = "resources.arsc"
        private const val RESOURCES_ARSC_ALIGNMENT_BYTES = 4L

        private val APK_ZIP_MAGIC = byteArrayOf(0x50, 0x4B, 0x03, 0x04)

        internal val githubJson = Json {
            ignoreUnknownKeys = true
            coerceInputValues = true
            isLenient = true
        }

        internal fun parseSingleRelease(rawJson: String): GithubReleaseDto {
            return githubJson.decodeFromString(GithubReleaseDto.serializer(), rawJson)
        }

        internal fun parseReleaseList(rawJson: String): List<GithubReleaseDto> {
            return githubJson.decodeFromString(
                ListSerializer(GithubReleaseDto.serializer()),
                rawJson
            )
        }

        // Only the phone edition has an in-app updater. The fallback list can include TV
        // prereleases, and a custom repository can list both editions as universal APKs.
        private val tvAsset = Regex("""(?:^|[-_.])tv(?:[-_.]|$)""", RegexOption.IGNORE_CASE)

        private fun GithubReleaseDto.isTvOnly(): Boolean {
            if (tvAsset.containsMatchIn(tagName)) return true
            val apks = assets.filter { it.name.endsWith(".apk", ignoreCase = true) }
            return apks.isNotEmpty() && apks.all { tvAsset.containsMatchIn(it.name) }
        }

        internal fun selectNewestRelease(releases: List<GithubReleaseDto>): GithubReleaseDto? {
            val published = releases.filter { !it.draft && it.tagName.isNotBlank() && !it.isTvOnly() }
            if (published.isEmpty()) return null
            return published.maxWithOrNull { a, b ->
                VersionComparator.compareVersions(a.tagName, b.tagName)
            } ?: published.first()
        }

        private enum class AbiTokenKind {
            KNOWN,
            UNIVERSAL,
            UNKNOWN
        }

        private data class AbiRule(
            val pattern: String,
            val kind: AbiTokenKind,
            val canonicalAbi: String? = null,
            val isCanonical: Boolean = false
        ) {
            val exactRegex: Regex = Regex("^$pattern$")
        }

        // Order matters: longer/specific compound known tokens first, then compound unknown tokens
        // sharing those prefixes (so e.g. arm64-v9a or mips64el never degrades to arm64 or mips),
        // then single-word known tokens, and finally fallback unknown architecture tokens.
        private val ABI_RULES: List<AbiRule> = listOf(
            // 1. Canonical & compound known ABIs
            AbiRule("arm64-v8a", AbiTokenKind.KNOWN, canonicalAbi = "arm64-v8a", isCanonical = true),
            AbiRule("arm64[-_]?v8a?", AbiTokenKind.KNOWN, canonicalAbi = "arm64-v8a"),
            AbiRule("arm[-_]?v8a?", AbiTokenKind.KNOWN, canonicalAbi = "arm64-v8a"),
            AbiRule("armeabi-v7a", AbiTokenKind.KNOWN, canonicalAbi = "armeabi-v7a", isCanonical = true),
            AbiRule("armeabi[-_]?v7a?", AbiTokenKind.KNOWN, canonicalAbi = "armeabi-v7a"),
            AbiRule("arm32[-_]?v7a?", AbiTokenKind.KNOWN, canonicalAbi = "armeabi-v7a"),
            AbiRule("arm[-_]?v7a?", AbiTokenKind.KNOWN, canonicalAbi = "armeabi-v7a"),
            AbiRule("armv[56][a-z0-9]*", AbiTokenKind.KNOWN, canonicalAbi = "armeabi"),
            AbiRule("x86_64", AbiTokenKind.KNOWN, canonicalAbi = "x86_64", isCanonical = true),
            AbiRule("x86[-_]?64", AbiTokenKind.KNOWN, canonicalAbi = "x86_64"),
            AbiRule("riscv64", AbiTokenKind.KNOWN, canonicalAbi = "riscv64", isCanonical = true),
            AbiRule("riscv[-_]64", AbiTokenKind.KNOWN, canonicalAbi = "riscv64"),
            AbiRule("mips64", AbiTokenKind.KNOWN, canonicalAbi = "mips64", isCanonical = true),
            AbiRule("mips[-_]64", AbiTokenKind.KNOWN, canonicalAbi = "mips64"),

            // 2. Compound unknown / unsupported architecture variants (must precede shorter prefixes)
            AbiRule("arm64[-_](?:v\\d+[a-z0-9]*|be|le|ilp32)", AbiTokenKind.UNKNOWN),
            AbiRule("armeabi[-_]v\\d+[a-z0-9]*", AbiTokenKind.UNKNOWN),
            AbiRule("arm[-_]v\\d+[a-z0-9]*", AbiTokenKind.UNKNOWN),
            AbiRule("x86[-_](?:32|64[a-z0-9]+|pae)", AbiTokenKind.UNKNOWN),
            AbiRule("mips64[-_]?(?:el|le)", AbiTokenKind.UNKNOWN),
            AbiRule("mips[-_]?(?:el|le)", AbiTokenKind.UNKNOWN),
            AbiRule("riscv[-_]?32", AbiTokenKind.UNKNOWN),
            AbiRule("aarch64[-_]?be", AbiTokenKind.UNKNOWN),

            // 3. Single-word known ABIs & universal markers
            AbiRule("aarch64", AbiTokenKind.KNOWN, canonicalAbi = "arm64-v8a"),
            AbiRule("arm64", AbiTokenKind.KNOWN, canonicalAbi = "arm64-v8a"),
            AbiRule("arm32", AbiTokenKind.KNOWN, canonicalAbi = "armeabi-v7a"),
            AbiRule("armeabi", AbiTokenKind.KNOWN, canonicalAbi = "armeabi", isCanonical = true),
            AbiRule("amd64", AbiTokenKind.KNOWN, canonicalAbi = "x86_64"),
            AbiRule("x64", AbiTokenKind.KNOWN, canonicalAbi = "x86_64"),
            AbiRule("x86", AbiTokenKind.KNOWN, canonicalAbi = "x86", isCanonical = true),
            AbiRule("i[3-6]86", AbiTokenKind.KNOWN, canonicalAbi = "x86"),
            AbiRule("ia32", AbiTokenKind.KNOWN, canonicalAbi = "x86"),
            AbiRule("mips", AbiTokenKind.KNOWN, canonicalAbi = "mips", isCanonical = true),
            AbiRule("universal", AbiTokenKind.UNIVERSAL),
            AbiRule("fat", AbiTokenKind.UNIVERSAL),
            AbiRule("all", AbiTokenKind.UNIVERSAL),

            // 4. Unrecognized / non-Android architecture tokens (must NEVER be scored as ABI-neutral)
            AbiRule("loongarch[a-z0-9]*", AbiTokenKind.UNKNOWN),
            AbiRule("ppc64le|ppc64be|ppc64|ppc32|ppc|powerpc[a-z0-9]*", AbiTokenKind.UNKNOWN),
            AbiRule("s390x|s390|sparc64|sparcv9|sparc|ia64", AbiTokenKind.UNKNOWN),
            AbiRule("armhf|armel|armeb|armbe|armle|aarch32", AbiTokenKind.UNKNOWN),
            AbiRule("armv\\d+[a-z0-9]*", AbiTokenKind.UNKNOWN),
            AbiRule("arm64[a-z0-9]+|armeabi[a-z0-9]+|arm32[a-z0-9]+", AbiTokenKind.UNKNOWN),
            AbiRule("x86[a-z0-9]+", AbiTokenKind.UNKNOWN),
            AbiRule("riscv[a-z0-9]+|mips[a-z0-9]+", AbiTokenKind.UNKNOWN),
            AbiRule("i\\d86", AbiTokenKind.UNKNOWN)
        )

        private val ABI_TOKEN_REGEX = Regex(
            "(?<![a-z0-9])(?:${ABI_RULES.joinToString("|") { it.pattern }})(?![a-z0-9])"
        )

        private val STRONG_SPLIT_APK_REGEX = Regex(
            listOf(
                "(^|[-_.])split[-_]?config($|[-_.])",
                "^split[._-]",
                "^config[._-]",
                "(?<![a-z0-9])config\\.(arm|x86|mips|riscv|ldpi|mdpi|hdpi|xhdpi|xxhdpi|xxxhdpi|tvdpi|[a-z]{2}(?:_[a-z]{2})?)(?![a-z0-9])",
                "^base[-_.](master|arm[a-z0-9_-]*|x86[a-z0-9_-]*|mips[a-z0-9_-]*|riscv[a-z0-9_-]*|[a-z]{2}(?:[-_][a-z0-9]{2,4})?)$"
            ).joinToString("|")
        )

        private val AMBIGUOUS_SPLIT_APK_REGEX = Regex(
            listOf(
                "(^|[-_.])feature($|[-_.])",
                "(^|[-_.])(ldpi|mdpi|hdpi|xhdpi|xxhdpi|xxxhdpi|tvdpi)($|[-_.])",
                "(^|[-_.])split($|[-_.])",
                "(^|[-_.])config($|[-_.])"
            ).joinToString("|")
        )

        private val RELEASE_TOKEN_REGEX = Regex("(?<![a-z0-9])release(?![a-z0-9])")
        private val SIGNED_TOKEN_REGEX = Regex("(?<![a-z0-9])signed(?![a-z0-9])")
        private val DEBUG_TOKEN_REGEX = Regex("(?<![a-z0-9])debug(?![a-z0-9])")

        private fun exactSupportedAbis(abis: List<String>): List<String> {
            if (abis.isEmpty()) return emptyList()
            return abis.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        }

        internal fun deviceSupportedAbis(): List<String> {
            val abis = runCatching { Build.SUPPORTED_ABIS }.getOrNull() ?: return emptyList()
            return exactSupportedAbis(abis.asList())
        }

        internal fun deviceApiLevel(): Int {
            val sdkInt = runCatching { Build.VERSION.SDK_INT }.getOrDefault(0)
            return if (sdkInt > 0) sdkInt else APP_MIN_SDK_FALLBACK
        }

        internal fun deviceExtensionVersion(sdkVersion: Int): Int? {
            if (sdkVersion < Build.VERSION_CODES.R) return null
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                try {
                    SdkExtensions.getExtensionVersion(sdkVersion).takeIf { it >= 0 }
                } catch (_: Throwable) {
                    null
                }
            } else {
                0
            }
        }

        /**
         * Minimum numeric `targetSdkVersion` accepted for normal APK installation on [deviceSdkInt]
         * (matching AOSP `PackageInstallerService` / `InstallPackageHelper`
         * `INSTALL_FAILED_DEPRECATED_SDK_VERSION` enforcement):
         * - Android 15 (API 35) and Android 16+ block `targetSdkVersion < 24`.
         * - Android 14 (API 34) blocks `targetSdkVersion < 23`.
         * - Android 13 (API 33) and earlier impose no minimum numeric `targetSdkVersion` install floor.
         */
        internal fun minimumInstallableTargetSdk(deviceSdkInt: Int): Int = when {
            deviceSdkInt >= 35 -> 24
            deviceSdkInt == 34 -> 23
            else -> 1
        }

        internal fun deviceSdkCodename(): String {
            val codename = runCatching { Build.VERSION.CODENAME }.getOrNull()?.trim()
            return if (!codename.isNullOrEmpty()) codename else "REL"
        }

        internal fun activeCodenamesFromSingleCodename(codename: String): Set<String> {
            val trimmed = codename.trim()
            return if (trimmed.isEmpty() || trimmed.equals("REL", ignoreCase = true)) {
                emptySet()
            } else {
                setOf(trimmed)
            }
        }

        internal fun deviceActiveCodenames(): Set<String> {
            val active = LinkedHashSet<String>()
            try {
                val field = Build.VERSION::class.java.getField("ACTIVE_CODENAMES")
                val rawArray = field.get(null) as? Array<*>
                rawArray?.forEach { entry ->
                    val name = (entry as? String)?.trim()
                    if (!name.isNullOrEmpty() && !name.equals("REL", ignoreCase = true)) {
                        active.add(name)
                    }
                }
            } catch (_: Throwable) {
                // Hidden field unavailable on plain JVM or restricted runtimes; fall back to CODENAME.
            }
            val codename = deviceSdkCodename().trim()
            if (codename.isNotEmpty() && !codename.equals("REL", ignoreCase = true)) {
                active.add(codename)
            }
            return active
        }

        /**
         * Computes AOSP `Build.VERSION.RESOURCES_SDK_INT` (`SDK_INT + ACTIVE_CODENAMES.length`)
         * for resource qualifier resolution (`-vN` in `resources.arsc`), ignoring blank or `"REL"`
         * sentinel entries.
         */
        internal fun computeResourcesSdkInt(
            deviceSdkInt: Int,
            activeCodenames: Set<String>
        ): Int {
            if (deviceSdkInt <= 0) return 0
            val activePreviewCount = activeCodenames.count { name ->
                val trimmed = name.trim()
                trimmed.isNotEmpty() && !trimmed.equals("REL", ignoreCase = true)
            }
            return deviceSdkInt + activePreviewCount
        }

        internal fun deviceResourcesSdkInt(): Int {
            val reflected = runCatching {
                val field = Build.VERSION::class.java.getField("RESOURCES_SDK_INT")
                (field.get(null) as? Int)?.takeIf { it > 0 }
            }.getOrNull()
            return reflected ?: computeResourcesSdkInt(deviceApiLevel(), deviceActiveCodenames())
        }

        internal fun normalizeAospPreviewCodename(rawCodename: String): String {
            val trimmed = rawCodename.trim()
            if (trimmed.isEmpty()) return ""
            val dotIdx = trimmed.indexOf('.')
            return if (dotIdx == -1) trimmed else trimmed.substring(0, dotIdx)
        }

        /**
         * Matches AOSP `FrameworkParsingPackageUtils.matchTargetCode`:
         * strips any optional `.<fingerprint>` suffix from both [requiredCodename] and each active
         * codename, rejects empty or `"REL"` codenames, and checks exact membership in
         * [activeCodenames].
         */
        internal fun matchAospPreviewCodename(
            activeCodenames: Set<String>,
            requiredCodename: String
        ): Boolean {
            val baseCodename = normalizeAospPreviewCodename(requiredCodename)
            if (baseCodename.isEmpty() || baseCodename.equals("REL", ignoreCase = true)) {
                return false
            }
            return activeCodenames.any { active ->
                val normalizedActive = normalizeAospPreviewCodename(active)
                normalizedActive.isNotEmpty() &&
                    !normalizedActive.equals("REL", ignoreCase = true) &&
                    normalizedActive == baseCodename
            }
        }

        private fun classifyAbiToken(token: String): AbiRule? =
            ABI_RULES.firstOrNull { it.exactRegex.matches(token) }

        private fun normalizeAbiName(raw: String): String? {
            val cleaned = raw.trim().lowercase(Locale.ROOT)
            if (cleaned.isEmpty()) return null
            val matched = classifyAbiToken(cleaned)
            return if (matched?.kind == AbiTokenKind.KNOWN && matched.canonicalAbi != null) {
                matched.canonicalAbi
            } else {
                cleaned
            }
        }

        private fun normalizeSupportedAbis(abis: List<String>): List<String> {
            if (abis.isEmpty()) return emptyList()
            return abis.mapNotNull(::normalizeAbiName).distinct()
        }

        internal fun rankCompatibleApkAssets(
            assets: List<GithubAssetDto>,
            supportedAbis: List<String> = deviceSupportedAbis()
        ): List<GithubAssetDto> {
            val normalizedAbis = normalizeSupportedAbis(supportedAbis)
            return assets
                .asSequence()
                .filter { it.name.endsWith(".apk", ignoreCase = true) && !tvAsset.containsMatchIn(it.name) }
                .mapNotNull { asset ->
                    val score = scoreApkAsset(asset.name, normalizedAbis) ?: return@mapNotNull null
                    asset to score
                }
                .sortedByDescending { it.second }
                .map { it.first }
                .toList()
        }

        internal fun selectBestApkAsset(
            assets: List<GithubAssetDto>,
            supportedAbis: List<String> = deviceSupportedAbis()
        ): GithubAssetDto? = rankCompatibleApkAssets(assets, supportedAbis).firstOrNull()

        internal fun scoreApkAsset(
            fileName: String,
            supportedAbis: List<String> = deviceSupportedAbis()
        ): Int? {
            val base = fileName.trim().lowercase(Locale.ROOT).removeSuffix(".apk")
            if (base.isEmpty()) return null

            val advertisedAbis = LinkedHashMap<String, Boolean>()
            var hasUniversalToken = false
            for (match in ABI_TOKEN_REGEX.findAll(base)) {
                val rule = classifyAbiToken(match.value) ?: continue
                when (rule.kind) {
                    AbiTokenKind.UNKNOWN -> return null
                    AbiTokenKind.UNIVERSAL -> hasUniversalToken = true
                    AbiTokenKind.KNOWN -> {
                        val canonical = rule.canonicalAbi ?: continue
                        val prevCanonical = advertisedAbis[canonical] ?: false
                        advertisedAbis[canonical] = prevCanonical || rule.isCanonical
                    }
                }
            }

            val abiScore: Int = when {
                advertisedAbis.isEmpty() && hasUniversalToken -> 90
                advertisedAbis.isEmpty() -> 85
                else -> {
                    val normalizedDeviceAbis = normalizeSupportedAbis(supportedAbis)
                    if (normalizedDeviceAbis.isEmpty()) return null
                    val bestIndex = normalizedDeviceAbis.indexOfFirst { it in advertisedAbis }
                    if (bestIndex < 0) return null
                    if (bestIndex == 0) {
                        val isCanonicalName = advertisedAbis[normalizedDeviceAbis[0]] == true
                        if (isCanonicalName) 100 else 95
                    } else {
                        (70 - bestIndex * 5).coerceAtLeast(10)
                    }
                }
            }

            val buildVariantBonus = when {
                RELEASE_TOKEN_REGEX.containsMatchIn(base) -> 3
                SIGNED_TOKEN_REGEX.containsMatchIn(base) -> 2
                DEBUG_TOKEN_REGEX.containsMatchIn(base) -> -2
                else -> 0
            }

            // Treat split/config/density/feature filename hints as ranking penalties rather than
            // hard exclusions so legitimate standalone APKs (e.g. feature-preview or hdpi builds)
            // still reach download + binary AXML AndroidManifest.xml verification, while clean
            // standalone/universal APKs always rank strictly ahead of split-looking names.
            val splitHintPenalty = when {
                STRONG_SPLIT_APK_REGEX.containsMatchIn(base) -> 60
                AMBIGUOUS_SPLIT_APK_REGEX.containsMatchIn(base) -> 30
                else -> 0
            }

            return (abiScore + buildVariantBonus - splitHintPenalty).coerceAtLeast(1)
        }

        private fun readU16Le(data: ByteArray, offset: Int): Int {
            return (data[offset].toInt() and 0xFF) or
                ((data[offset + 1].toInt() and 0xFF) shl 8)
        }

        private fun readI32Le(data: ByteArray, offset: Int): Int {
            return (data[offset].toInt() and 0xFF) or
                ((data[offset + 1].toInt() and 0xFF) shl 8) or
                ((data[offset + 2].toInt() and 0xFF) shl 16) or
                ((data[offset + 3].toInt() and 0xFF) shl 24)
        }

        private fun readU32Le(data: ByteArray, offset: Int): Long =
            readI32Le(data, offset).toLong() and 0xFFFF_FFFFL

        private fun readI64Le(data: ByteArray, offset: Int): Long {
            val lo = readU32Le(data, offset)
            val hi = readU32Le(data, offset + 4)
            return lo or (hi shl 32)
        }

        private class AxmlStringPool(
            private val data: ByteArray,
            private val chunkStart: Int,
            private val chunkEnd: Int,
            private val headerSize: Int,
            private val stringCount: Int,
            private val stringsStart: Int,
            private val isUtf8: Boolean
        ) {
            private val cache = arrayOfNulls<String>(stringCount)

            fun getString(index: Int): String? {
                if (index < 0 || index >= stringCount) return null
                cache[index]?.let { return it }
                val offsetEntryPos = chunkStart + headerSize + index * 4
                if (offsetEntryPos + 4 > chunkEnd) return null
                val relOffset = readU32Le(data, offsetEntryPos)
                val absStartLong = chunkStart.toLong() + stringsStart.toLong() + relOffset
                if (absStartLong < 0L || absStartLong >= chunkEnd.toLong()) return null
                var p = absStartLong.toInt()
                val decoded = if (isUtf8) {
                    if (p >= chunkEnd) return null
                    val u16First = data[p++].toInt() and 0xFF
                    if ((u16First and 0x80) != 0) {
                        if (p >= chunkEnd) return null
                        p++
                    }
                    if (p >= chunkEnd) return null
                    val u8First = data[p++].toInt() and 0xFF
                    val u8Len = if ((u8First and 0x80) != 0) {
                        if (p >= chunkEnd) return null
                        val u8Second = data[p++].toInt() and 0xFF
                        ((u8First and 0x7F) shl 8) or u8Second
                    } else {
                        u8First
                    }
                    if (p.toLong() + u8Len.toLong() > chunkEnd.toLong()) return null
                    String(data, p, u8Len, Charsets.UTF_8)
                } else {
                    if (p + 2 > chunkEnd) return null
                    val w0 = readU16Le(data, p)
                    p += 2
                    val u16Len = if ((w0 and 0x8000) != 0) {
                        if (p + 2 > chunkEnd) return null
                        val w1 = readU16Le(data, p)
                        p += 2
                        ((w0 and 0x7FFF) shl 16) or w1
                    } else {
                        w0
                    }
                    val byteLenLong = u16Len.toLong() * 2L
                    if (p.toLong() + byteLenLong > chunkEnd.toLong()) return null
                    String(data, p, byteLenLong.toInt(), Charsets.UTF_16LE)
                }
                cache[index] = decoded
                return decoded
            }
        }

        private fun readEntryBytesLimited(input: InputStream, maxBytes: Int): ByteArray? {
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            var total = 0
            while (true) {
                val read = input.read(buf)
                if (read < 0) break
                if (read == 0) continue
                total += read
                if (total > maxBytes) return null
                out.write(buf, 0, read)
            }
            return out.toByteArray()
        }

        /**
         * Validates an Android package name using AOSP `FrameworkParsingPackageUtils.validateName`
         * (`requireSeparator = true, requireFilename = true`) and `MAX_FILE_NAME_SIZE` (223).
         */
        internal fun isValidAndroidPackageName(name: String?): Boolean {
            if (name.isNullOrEmpty() || name.length > MAX_ANDROID_PACKAGE_NAME_LENGTH) return false
            var hasSep = false
            var front = true
            for (i in 0 until name.length) {
                val c = name[i]
                if (c in 'a'..'z' || c in 'A'..'Z') {
                    front = false
                } else if (!front && (c in '0'..'9' || c == '_')) {
                    continue
                } else if (!front && c == '.') {
                    hasSep = true
                    front = true
                } else {
                    return false
                }
            }
            return hasSep && !front
        }

        private data class ResolvedArscEntry(
            val valueType: Int,
            val valueData: Int,
            val configDensity: Int,
            val configSdkVersion: Int
        )

        private fun resolveSystemIntegerResource(resId: Int): Int? {
            return runCatching {
                Resources.getSystem()?.getInteger(resId)
            }.getOrNull()
        }

        private fun readConfigU8(data: ByteArray, configStart: Int, configLen: Int, fieldOffset: Int): Int {
            return if (fieldOffset < configLen) {
                data[configStart + fieldOffset].toInt() and 0xFF
            } else {
                0
            }
        }

        private fun readConfigU16(data: ByteArray, configStart: Int, configLen: Int, fieldOffset: Int): Int {
            return when {
                fieldOffset + 2 <= configLen -> readU16Le(data, configStart + fieldOffset)
                fieldOffset < configLen -> data[configStart + fieldOffset].toInt() and 0xFF
                else -> 0
            }
        }

        /**
         * Matches AOSP `ResTable_config::match(installerSettings)` against the configuration
         * applied by `DefaultSplitAssetLoader#getBaseAssetManager()`:
         * `assets.setConfiguration(0, 0, null, new String[0], 0, ..., Build.VERSION.RESOURCES_SDK_INT)`.
         *
         * Every field in `installerSettings` is zero/empty except `sdkVersion = resourcesSdkInt`:
         * - Non-zero IMSI, locale (`language`, `country`, `localeScript`, `localeVariant`,
         *   `localeNumberingSystem`), orientation, touchscreen, input, `grammaticalInflection`,
         *   screen size/dp/layout/round, UI mode, color mode, `minorVersion`, or unknown trailing
         *   bytes beyond `sizeof(ResTable_config)` (64) fail to match.
         * - `density` always matches per AOSP `ResTable_config::match()` and is ranked in
         *   [isBetterArscCandidate].
         * - `sdkVersion` matches iff `sdkVersion == 0 || sdkVersion <= resourcesSdkInt.coerceAtLeast(0)`.
         */
        internal fun matchesInstallerResTableConfig(
            arscBytes: ByteArray,
            configStart: Int,
            configLen: Int,
            resourcesSdkInt: Int
        ): Boolean {
            val effectiveReqSdk = resourcesSdkInt.coerceAtLeast(0)

            // 4..7: imsi (mcc, mnc)
            if (readConfigU16(arscBytes, configStart, configLen, 4) != 0) return false
            if (readConfigU16(arscBytes, configStart, configLen, 6) != 0) return false

            // 8..11: locale (language[2], country[2])
            for (off in 8..11) {
                if (readConfigU8(arscBytes, configStart, configLen, off) != 0) return false
            }

            // 12..15: screenType (orientation, touchscreen, density) — density always matches
            if (readConfigU8(arscBytes, configStart, configLen, 12) != 0) return false
            if (readConfigU8(arscBytes, configStart, configLen, 13) != 0) return false

            // 16..19: input (keyboard, navigation, inputFlags) + grammaticalInflection
            if (readConfigU8(arscBytes, configStart, configLen, 16) != 0) return false
            if (readConfigU8(arscBytes, configStart, configLen, 17) != 0) return false
            if ((readConfigU8(arscBytes, configStart, configLen, 18) and RES_CONFIG_MASK_INPUT_FLAGS) != 0) {
                return false
            }
            if (readConfigU8(arscBytes, configStart, configLen, 19) != 0) return false

            // 20..23: screenSize (screenWidth, screenHeight)
            if (readConfigU16(arscBytes, configStart, configLen, 20) != 0) return false
            if (readConfigU16(arscBytes, configStart, configLen, 22) != 0) return false

            // 24..27: version (sdkVersion, minorVersion)
            val sdkVersion = readConfigU16(arscBytes, configStart, configLen, 24)
            if (sdkVersion != 0 && sdkVersion > effectiveReqSdk) return false
            if (readConfigU16(arscBytes, configStart, configLen, 26) != 0) return false

            // 28..31: screenConfig (screenLayout, uiMode, smallestScreenWidthDp)
            if (readConfigU8(arscBytes, configStart, configLen, 28) != 0) return false
            if ((readConfigU8(arscBytes, configStart, configLen, 29) and RES_CONFIG_MASK_UI_MODE) != 0) {
                return false
            }
            if (readConfigU16(arscBytes, configStart, configLen, 30) != 0) return false

            // 32..35: screenSizeDp (screenWidthDp, screenHeightDp)
            if (readConfigU16(arscBytes, configStart, configLen, 32) != 0) return false
            if (readConfigU16(arscBytes, configStart, configLen, 34) != 0) return false

            // 36..39: localeScript[4], 40..47: localeVariant[8]
            for (off in 36..47) {
                if (readConfigU8(arscBytes, configStart, configLen, off) != 0) return false
            }

            // 48..51: screenConfig2 (screenLayout2, colorMode, screenConfigPad2)
            if ((readConfigU8(arscBytes, configStart, configLen, 48) and RES_CONFIG_MASK_SCREEN_ROUND) != 0) {
                return false
            }
            if ((readConfigU8(arscBytes, configStart, configLen, 49) and RES_CONFIG_MASK_COLOR_MODE) != 0) {
                return false
            }

            // 52: bool localeScriptWasComputed (internal flag ignored when locale is empty)
            // 53..60: localeNumberingSystem[8]
            for (off in 53..60) {
                if (readConfigU8(arscBytes, configStart, configLen, off) != 0) return false
            }

            // 61..63: struct alignment padding (sizeof(ResTable_config) == 64)
            // >= 64: unknown future qualifiers cannot match empty installer settings
            for (off in RES_CONFIG_STRUCT_SIZE until configLen) {
                if (arscBytes[configStart + off].toInt() != 0) return false
            }

            return true
        }

        /**
         * Matches AOSP `ResTable_config::isBetterThan(currentBest, &installerSettings)` for two
         * candidates that already satisfied [matchesInstallerResTableConfig].
         *
         * Uses [platformSdkInt] to select the platform's exact `ResourceTypes.cpp` density rule:
         * - Android 11–12L (API 30–32, `platformSdkInt in 1..32`): weighted 2x downscale-vs-upscale
         *   formula (`((2 * l) - requestedDensity) * h > requestedDensity * requestedDensity`).
         * - Android 13+ (API 33+, or unspecified `platformSdkInt <= 0`): always-prefer-scaling-down
         *   formula (`h == requestedDensity` / `l >= requestedDensity` / `else`).
         *
         * Uses [resourcesSdkInt] (`Build.VERSION.RESOURCES_SDK_INT`) for `-vN` SDK ranking.
         */
        private fun isBetterArscCandidate(
            candidate: ResolvedArscEntry,
            currentBest: ResolvedArscEntry?,
            resourcesSdkInt: Int,
            platformSdkInt: Int
        ): Boolean {
            if (currentBest == null) return true

            if (candidate.configDensity != currentBest.configDensity) {
                val thisDensity = if (candidate.configDensity != 0) {
                    candidate.configDensity
                } else {
                    RES_CONFIG_DENSITY_MEDIUM
                }
                val otherDensity = if (currentBest.configDensity != 0) {
                    currentBest.configDensity
                } else {
                    RES_CONFIG_DENSITY_MEDIUM
                }

                // Exact AOSP ResourceTypes.cpp: always prefer DENSITY_ANY over scaling a density bucket.
                if (thisDensity == RES_CONFIG_DENSITY_ANY) return true
                if (otherDensity == RES_CONFIG_DENSITY_ANY) return false

                // DefaultSplitAssetLoader sets requested.density = 0 -> AOSP defaults to DENSITY_MEDIUM (160).
                val requestedDensity = RES_CONFIG_DENSITY_MEDIUM

                var h = thisDensity
                var l = otherDensity
                var imBigger = true
                if (l > h) {
                    val tmp = l
                    l = h
                    h = tmp
                    imBigger = false
                }

                return if (platformSdkInt in 1 until Build.VERSION_CODES.TIRAMISU) {
                    // Android 11-12L (API 30-32) AOSP ResourceTypes.cpp weighted rule:
                    // saying that scaling down is 2x better than up when l < requestedDensity < h.
                    when {
                        requestedDensity >= h -> imBigger
                        l >= requestedDensity -> !imBigger
                        ((2 * l) - requestedDensity) * h > requestedDensity * requestedDensity -> !imBigger
                        else -> imBigger
                    }
                } else {
                    // Android 13+ (API 33+) AOSP ResourceTypes.cpp: always prefer scaling down.
                    when {
                        h == requestedDensity -> imBigger
                        l >= requestedDensity -> !imBigger
                        else -> imBigger
                    }
                }
            }

            val effectiveReqSdk = resourcesSdkInt.coerceAtLeast(0)
            if (candidate.configSdkVersion != currentBest.configSdkVersion && effectiveReqSdk > 0) {
                return candidate.configSdkVersion > currentBest.configSdkVersion
            }

            return false
        }

        /**
         * Resolves an Android integer resource ID (e.g. `0x7f...` `@integer/...`) from an APK's
         * binary `resources.arsc` table following AOSP `DefaultSplitAssetLoader`,
         * `ResTable_config::match`, `ResTable_config::isBetterThan`, and `AssetManager2`.
         *
         * Supports standard 32-bit entry offset tables, `FLAG_OFFSET16` (`0x02`), `FLAG_SPARSE`
         * (`0x01`), standard `ResTable_entry` + `Res_value`, and compact 8-byte `FLAG_COMPACT`
         * (`0x0008`) entries. Filters strictly against the installer's empty `ResTable_config`
         * with `sdkVersion = resourcesSdkInt` (`Build.VERSION.RESOURCES_SDK_INT`), ranks matched
         * candidates via AOSP density (selected by [platformSdkInt]) & SDK (selected by
         * [resourcesSdkInt]) rules, follows chained `@integer` aliases up to
         * [MAX_RESOURCE_REF_DEPTH] with cycle detection, and returns `null` when no matching
         * configuration defines an integer entry.
         */
        internal fun resolveApkIntegerResource(
            arscBytes: ByteArray,
            resId: Int,
            resourcesSdkInt: Int = 0,
            platformSdkInt: Int = resourcesSdkInt
        ): Int? {
            if (resId == 0) return null
            if (arscBytes.size < 12 || arscBytes.size > MAX_RESOURCES_ARSC_BYTES) {
                return if (((resId ushr 24) and 0xFF) == 0x01) {
                    resolveSystemIntegerResource(resId)
                } else {
                    null
                }
            }
            val tableType = readU16Le(arscBytes, 0)
            val tableHeaderSize = readU16Le(arscBytes, 2)
            val tableSizeLong = readU32Le(arscBytes, 4)
            if (tableType != RES_TABLE_TYPE ||
                tableHeaderSize < 12 ||
                tableSizeLong < tableHeaderSize.toLong() ||
                tableSizeLong > arscBytes.size.toLong()
            ) {
                return null
            }
            val tableEnd = tableSizeLong.toInt()

            var currentResId = resId
            val visited = HashSet<Int>(MAX_RESOURCE_REF_DEPTH)
            for (depth in 0 until MAX_RESOURCE_REF_DEPTH) {
                if (currentResId == 0 || !visited.add(currentResId)) return null
                val targetPkgId = (currentResId ushr 24) and 0xFF
                val targetTypeId = (currentResId ushr 16) and 0xFF
                val targetEntryIndex = currentResId and 0xFFFF
                if (targetPkgId == 0 || targetTypeId == 0) return null

                var bestCandidate: ResolvedArscEntry? = null
                var offset = tableHeaderSize
                while (offset + 8 <= tableEnd) {
                    val chunkType = readU16Le(arscBytes, offset)
                    val chunkHeaderSize = readU16Le(arscBytes, offset + 2)
                    val chunkSizeLong = readU32Le(arscBytes, offset + 4)
                    if (chunkHeaderSize < 8 ||
                        chunkSizeLong < chunkHeaderSize.toLong() ||
                        offset.toLong() + chunkSizeLong > tableEnd.toLong()
                    ) {
                        return null
                    }
                    val chunkEnd = offset + chunkSizeLong.toInt()

                    if (chunkType == RES_TABLE_PACKAGE_TYPE && chunkHeaderSize >= 12) {
                        val pkgId = readU32Le(arscBytes, offset + 8)
                        if (pkgId == targetPkgId.toLong()) {
                            var subOffset = offset + chunkHeaderSize
                            while (subOffset + 8 <= chunkEnd) {
                                val subType = readU16Le(arscBytes, subOffset)
                                val subHeaderSize = readU16Le(arscBytes, subOffset + 2)
                                val subSizeLong = readU32Le(arscBytes, subOffset + 4)
                                if (subHeaderSize < 8 ||
                                    subSizeLong < subHeaderSize.toLong() ||
                                    subOffset.toLong() + subSizeLong > chunkEnd.toLong()
                                ) {
                                    return null
                                }
                                val subEnd = subOffset + subSizeLong.toInt()

                                if (subType == RES_TABLE_TYPE_TYPE && subHeaderSize >= 24) {
                                    val typeId = arscBytes[subOffset + 8].toInt() and 0xFF
                                    if (typeId == targetTypeId) {
                                        val typeFlags = arscBytes[subOffset + 9].toInt() and 0xFF
                                        val entryCountLong = readU32Le(arscBytes, subOffset + 12)
                                        val entriesStartLong = readU32Le(arscBytes, subOffset + 16)
                                        val configSizeLong = readU32Le(arscBytes, subOffset + 20)
                                        if (entriesStartLong >= subHeaderSize.toLong() &&
                                            entriesStartLong <= subSizeLong &&
                                            configSizeLong >= 4L &&
                                            20L + configSizeLong <= subHeaderSize.toLong()
                                        ) {
                                            val configStart = subOffset + 20
                                            val configLen = configSizeLong.toInt()
                                            if (matchesInstallerResTableConfig(
                                                    arscBytes = arscBytes,
                                                    configStart = configStart,
                                                    configLen = configLen,
                                                    resourcesSdkInt = resourcesSdkInt
                                                )
                                            ) {
                                                val configDensity = readConfigU16(arscBytes, configStart, configLen, 14)
                                                val configSdkVersion = readConfigU16(arscBytes, configStart, configLen, 24)
                                                val offsetsBase = subOffset + subHeaderSize
                                                val entriesBaseLong = subOffset.toLong() + entriesStartLong
                                                val offsetsBytesAvailable = entriesBaseLong - offsetsBase.toLong()

                                                var actualOffsetLong: Long? = null
                                                if ((typeFlags and RES_TABLE_TYPE_FLAG_SPARSE) != 0) {
                                                    if (entryCountLong * 4L <= offsetsBytesAvailable) {
                                                        val sparseCount = entryCountLong.toInt()
                                                        for (i in 0 until sparseCount) {
                                                            val recPos = offsetsBase + i * 4
                                                            val sparseIdx = readU16Le(arscBytes, recPos)
                                                            if (sparseIdx == targetEntryIndex) {
                                                                val off16 = readU16Le(arscBytes, recPos + 2)
                                                                if (off16 != 0xFFFF) {
                                                                    actualOffsetLong = off16.toLong() * 4L
                                                                }
                                                                break
                                                            }
                                                        }
                                                    }
                                                } else if ((typeFlags and RES_TABLE_TYPE_FLAG_OFFSET16) != 0) {
                                                    if (targetEntryIndex.toLong() < entryCountLong) {
                                                        val offPosLong = offsetsBase.toLong() + targetEntryIndex.toLong() * 2L
                                                        if (offPosLong + 2L <= entriesBaseLong) {
                                                            val off16 = readU16Le(arscBytes, offPosLong.toInt())
                                                            if (off16 != 0xFFFF) {
                                                                actualOffsetLong = off16.toLong() * 4L
                                                            }
                                                        }
                                                    }
                                                } else {
                                                    if (targetEntryIndex.toLong() < entryCountLong) {
                                                        val offPosLong = offsetsBase.toLong() + targetEntryIndex.toLong() * 4L
                                                        if (offPosLong + 4L <= entriesBaseLong) {
                                                            val off32 = readU32Le(arscBytes, offPosLong.toInt())
                                                            if (off32 != 0xFFFF_FFFFL) {
                                                                actualOffsetLong = off32
                                                            }
                                                        }
                                                    }
                                                }

                                                if (actualOffsetLong != null) {
                                                    val entryPosLong = entriesBaseLong + actualOffsetLong
                                                    if (entryPosLong >= entriesBaseLong &&
                                                        entryPosLong + 8L <= subEnd.toLong()
                                                    ) {
                                                        val entryPos = entryPosLong.toInt()
                                                        val word0 = readU16Le(arscBytes, entryPos)
                                                        val entryFlags = readU16Le(arscBytes, entryPos + 2)
                                                        var decodedType = -1
                                                        var decodedData = 0
                                                        var validLayout = true
                                                        if ((entryFlags and RES_TABLE_ENTRY_FLAG_COMPACT) != 0) {
                                                            if ((entryFlags and RES_TABLE_ENTRY_FLAG_COMPLEX) == 0) {
                                                                decodedType = (entryFlags ushr 8) and 0xFF
                                                                decodedData = readI32Le(arscBytes, entryPos + 4)
                                                            }
                                                        } else if ((entryFlags and RES_TABLE_ENTRY_FLAG_COMPLEX) == 0) {
                                                            val entrySize = word0
                                                            val valPosLong = entryPosLong + entrySize.toLong()
                                                            if (entrySize >= 8 && valPosLong + 8L <= subEnd.toLong()) {
                                                                val valPos = valPosLong.toInt()
                                                                val valSize = readU16Le(arscBytes, valPos)
                                                                if (valSize >= 8 &&
                                                                    valPosLong + valSize.toLong() <= subEnd.toLong()
                                                                ) {
                                                                    decodedType = arscBytes[valPos + 3].toInt() and 0xFF
                                                                    decodedData = readI32Le(arscBytes, valPos + 4)
                                                                } else {
                                                                    validLayout = false
                                                                }
                                                            } else {
                                                                validLayout = false
                                                            }
                                                        }
                                                        if (validLayout) {
                                                            val candidate = ResolvedArscEntry(
                                                                valueType = decodedType,
                                                                valueData = decodedData,
                                                                configDensity = configDensity,
                                                                configSdkVersion = configSdkVersion
                                                            )
                                                            if (isBetterArscCandidate(
                                                                    candidate = candidate,
                                                                    currentBest = bestCandidate,
                                                                    resourcesSdkInt = resourcesSdkInt,
                                                                    platformSdkInt = platformSdkInt
                                                                )
                                                            ) {
                                                                bestCandidate = candidate
                                                            }
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                                subOffset = subEnd
                            }
                        }
                    }
                    offset = chunkEnd
                }

                val winner = bestCandidate
                if (winner == null) {
                    return if (targetPkgId == 0x01) {
                        resolveSystemIntegerResource(currentResId)
                    } else {
                        null
                    }
                }
                when (winner.valueType) {
                    AXML_TYPE_INT_DEC, AXML_TYPE_INT_HEX -> return winner.valueData
                    AXML_TYPE_REFERENCE -> {
                        currentResId = winner.valueData
                    }
                    else -> return null
                }
            }
            return null
        }

        /**
         * Parses Android Binary XML (`AXML`) `AndroidManifest.xml` to verify that the APK is a valid
         * standalone package (not a configuration/ABI/feature split APK or split-requiring base APK)
         * and extracts whether `<application android:debuggable="true">` is enabled.
         */
        internal fun inspectBinaryAndroidManifest(
            data: ByteArray,
            resolveIntResource: ((Int) -> Int?)? = null
        ): BinaryManifestInspection {
            val invalidManifestErr =
                "下载文件校验失败：AndroidManifest.xml 不是有效的 Android 二进制清单（AXML），无法安装"
            if (data.size < 8) return BinaryManifestInspection(error = invalidManifestErr)

            val rootType = readU16Le(data, 0)
            val rootHeaderSize = readU16Le(data, 2)
            val rootSize = readU32Le(data, 4)
            if (rootType != RES_XML_TYPE ||
                rootHeaderSize < 8 ||
                rootSize < rootHeaderSize.toLong() ||
                rootSize > data.size.toLong()
            ) {
                return BinaryManifestInspection(error = invalidManifestErr)
            }

            val xmlEnd = rootSize.toInt()
            var offset = rootHeaderSize
            var stringPool: AxmlStringPool? = null
            var resourceIds = IntArray(0)
            var elementDepth = 0
            var inUsesSdkElement = false
            var sawManifest = false
            var sawManifestPackageAttr = false
            var manifestPackageName: String? = null
            var sawApplication = false
            var isDebuggable = false
            var minSdkVersion = 1
            var minSdkCodename: String? = null
            var targetSdkVersion: Int? = null
            var targetSdkCodename: String? = null
            var maxSdkVersion: Int? = null
            val requiredExtensionSdks = LinkedHashMap<Int, Int>()
            var extensionSdkError: String? = null

            fun extractAttrString(
                pool: AxmlStringPool,
                rawValueIdx: Int,
                valueType: Int,
                valueData: Int
            ): String? {
                if (valueType == AXML_TYPE_STRING) {
                    val str = pool.getString(valueData)
                    if (str != null) return str
                }
                if (rawValueIdx >= 0) {
                    return pool.getString(rawValueIdx)
                }
                return null
            }

            fun extractAttrBoolean(
                pool: AxmlStringPool,
                rawValueIdx: Int,
                valueType: Int,
                valueData: Int
            ): Boolean {
                return when (valueType) {
                    AXML_TYPE_INT_BOOLEAN, AXML_TYPE_INT_DEC, AXML_TYPE_INT_HEX -> valueData != 0
                    else -> extractAttrString(pool, rawValueIdx, valueType, valueData)
                        ?.trim()
                        .equals("true", ignoreCase = true)
                }
            }

            while (offset + 8 <= xmlEnd) {
                val chunkType = readU16Le(data, offset)
                val chunkHeaderSize = readU16Le(data, offset + 2)
                val chunkSizeLong = readU32Le(data, offset + 4)
                if (chunkHeaderSize < 8 ||
                    chunkSizeLong < chunkHeaderSize.toLong() ||
                    offset.toLong() + chunkSizeLong > xmlEnd.toLong()
                ) {
                    return BinaryManifestInspection(error = invalidManifestErr)
                }
                val chunkSize = chunkSizeLong.toInt()
                val chunkEnd = offset + chunkSize

                when (chunkType) {
                    RES_STRING_POOL_TYPE -> {
                        if (chunkHeaderSize < 28 || chunkSize < 28) {
                            return BinaryManifestInspection(error = invalidManifestErr)
                        }
                        val stringCountLong = readU32Le(data, offset + 8)
                        val flags = readI32Le(data, offset + 16)
                        val stringsStartLong = readU32Le(data, offset + 20)
                        if (stringCountLong > MAX_AXML_STRINGS.toLong()) {
                            return BinaryManifestInspection(error = invalidManifestErr)
                        }
                        val stringCount = stringCountLong.toInt()
                        val offsetsEndLong = chunkHeaderSize.toLong() + stringCountLong * 4L
                        if (offsetsEndLong > chunkSizeLong) {
                            return BinaryManifestInspection(error = invalidManifestErr)
                        }
                        if (stringCount > 0 &&
                            (stringsStartLong < offsetsEndLong || stringsStartLong > chunkSizeLong)
                        ) {
                            return BinaryManifestInspection(error = invalidManifestErr)
                        }
                        if (stringsStartLong > chunkSizeLong) {
                            return BinaryManifestInspection(error = invalidManifestErr)
                        }
                        stringPool = AxmlStringPool(
                            data = data,
                            chunkStart = offset,
                            chunkEnd = chunkEnd,
                            headerSize = chunkHeaderSize,
                            stringCount = stringCount,
                            stringsStart = stringsStartLong.toInt(),
                            isUtf8 = (flags and STRING_POOL_UTF8_FLAG) != 0
                        )
                    }

                    RES_XML_RESOURCE_MAP_TYPE -> {
                        val bodyBytes = chunkSize - chunkHeaderSize
                        val count = bodyBytes / 4
                        val ids = IntArray(count)
                        var pos = offset + chunkHeaderSize
                        for (i in 0 until count) {
                            ids[i] = readI32Le(data, pos)
                            pos += 4
                        }
                        resourceIds = ids
                    }

                    RES_XML_START_ELEMENT_TYPE -> {
                        val pool = stringPool ?: return BinaryManifestInspection(error = invalidManifestErr)
                        if (chunkHeaderSize < 16 || chunkSize - chunkHeaderSize < 20) {
                            return BinaryManifestInspection(error = invalidManifestErr)
                        }
                        val extOffset = offset + chunkHeaderSize
                        val elemNsIdx = readI32Le(data, extOffset)
                        if (elemNsIdx >= 0 && pool.getString(elemNsIdx) == null) {
                            return BinaryManifestInspection(error = invalidManifestErr)
                        }
                        val nameIdx = readI32Le(data, extOffset + 4)
                        val elemName = pool.getString(nameIdx)
                            ?: return BinaryManifestInspection(error = invalidManifestErr)
                        val attrStart = readU16Le(data, extOffset + 8)
                        val attrSize = readU16Le(data, extOffset + 10)
                        val attrCount = readU16Le(data, extOffset + 12)
                        val attrsBaseLong = extOffset.toLong() + attrStart.toLong()
                        if (attrCount > 0 &&
                            (attrSize < 20 || attrsBaseLong + attrCount.toLong() * attrSize.toLong() > chunkEnd.toLong())
                        ) {
                            return BinaryManifestInspection(error = invalidManifestErr)
                        }

                        if (elementDepth == 0) {
                            // Match AOSP ApkLiteParseUtils: root element is matched by local name.
                            if (elemName != "manifest") {
                                return BinaryManifestInspection(error = invalidManifestErr)
                            }
                            sawManifest = true
                            for (i in 0 until attrCount) {
                                val attrOffset = (attrsBaseLong + i.toLong() * attrSize.toLong()).toInt()
                                val attrNsIdx = readI32Le(data, attrOffset)
                                val attrNamespaceUri = if (attrNsIdx >= 0) {
                                    pool.getString(attrNsIdx)
                                        ?: return BinaryManifestInspection(error = invalidManifestErr)
                                } else {
                                    ""
                                }
                                val attrNameIdx = readI32Le(data, attrOffset + 4)
                                val rawValueIdx = readI32Le(data, attrOffset + 8)
                                val valueType = data[attrOffset + 15].toInt() and 0xFF
                                val valueData = readI32Le(data, attrOffset + 16)
                                val attrName = pool.getString(attrNameIdx).orEmpty()
                                val attrResId = if (attrNameIdx in resourceIds.indices) {
                                    resourceIds[attrNameIdx]
                                } else {
                                    0
                                }
                                val isAndroidNs = attrNamespaceUri == ANDROID_XML_NAMESPACE
                                val isUnnamespaced = attrNamespaceUri.isEmpty()

                                when {
                                    isUnnamespaced && attrName == "package" -> {
                                        val pkgVal = if (valueType == AXML_TYPE_STRING || (valueType == 0 && rawValueIdx >= 0)) {
                                            extractAttrString(pool, rawValueIdx, valueType, valueData)
                                        } else {
                                            null
                                        }
                                        if (!isValidAndroidPackageName(pkgVal)) {
                                            return BinaryManifestInspection(
                                                error = "下载文件校验失败：AndroidManifest.xml 的 package 属性缺失或无效，无法安装"
                                            )
                                        }
                                        sawManifestPackageAttr = true
                                        manifestPackageName = pkgVal
                                    }

                                    isUnnamespaced && attrName == "split" -> {
                                        val splitVal = extractAttrString(pool, rawValueIdx, valueType, valueData)
                                        val hasNonEmptyValue = !splitVal.isNullOrBlank() ||
                                            (valueType != AXML_TYPE_STRING && rawValueIdx < 0 && valueData != 0)
                                        if (hasNonEmptyValue) {
                                            return BinaryManifestInspection(
                                                error = "下载文件校验失败：安装包为非独立分包 APK（manifest split=${splitVal ?: valueData}），无法直接安装"
                                            )
                                        }
                                    }

                                    isUnnamespaced && attrName == "configForSplit" -> {
                                        val configVal = extractAttrString(pool, rawValueIdx, valueType, valueData)
                                        val hasNonEmptyValue = !configVal.isNullOrBlank() ||
                                            (valueType != AXML_TYPE_STRING && rawValueIdx < 0 && valueData != 0)
                                        if (hasNonEmptyValue) {
                                            return BinaryManifestInspection(
                                                error = "下载文件校验失败：安装包为配置分包 APK（manifest configForSplit=${configVal ?: valueData}），无法直接安装"
                                            )
                                        }
                                    }

                                    isAndroidNs &&
                                        (attrResId == ATTR_RES_ID_IS_FEATURE_SPLIT || attrName == "isFeatureSplit") -> {
                                        if (extractAttrBoolean(pool, rawValueIdx, valueType, valueData)) {
                                            return BinaryManifestInspection(
                                                error = "下载文件校验失败：安装包为动态功能分包 APK（manifest isFeatureSplit=true），无法直接安装"
                                            )
                                        }
                                    }

                                    isAndroidNs &&
                                        (attrResId == ATTR_RES_ID_IS_SPLIT_REQUIRED || attrName == "isSplitRequired") -> {
                                        if (extractAttrBoolean(pool, rawValueIdx, valueType, valueData)) {
                                            return BinaryManifestInspection(
                                                error = "下载文件校验失败：安装包为非独立基础包 APK（manifest isSplitRequired=true），无法独立安装"
                                            )
                                        }
                                    }

                                    isAndroidNs &&
                                        (attrResId == ATTR_RES_ID_REQUIRED_SPLIT_TYPES || attrName == "requiredSplitTypes") -> {
                                        val reqTypes = extractAttrString(pool, rawValueIdx, valueType, valueData)
                                        val hasNonEmptyValue = !reqTypes.isNullOrBlank() ||
                                            (valueType != AXML_TYPE_STRING && rawValueIdx < 0 && valueData != 0)
                                        if (hasNonEmptyValue) {
                                            return BinaryManifestInspection(
                                                error = "下载文件校验失败：安装包依赖外部拆包组件（manifest requiredSplitTypes=${reqTypes ?: valueData}），无法独立安装"
                                            )
                                        }
                                    }
                                }
                            }
                        } else if (elementDepth == 1 && sawManifest && elemName == "application") {
                            // Match AOSP ApkLiteParseUtils#parseBaseApkTags: accept prefix-qualified <x:application>
                            // by local element name while keeping strict Android namespace checks on attributes.
                            sawApplication = true
                            for (i in 0 until attrCount) {
                                val attrOffset = (attrsBaseLong + i.toLong() * attrSize.toLong()).toInt()
                                val attrNsIdx = readI32Le(data, attrOffset)
                                val attrNamespaceUri = if (attrNsIdx >= 0) {
                                    pool.getString(attrNsIdx)
                                        ?: return BinaryManifestInspection(error = invalidManifestErr)
                                } else {
                                    ""
                                }
                                val attrNameIdx = readI32Le(data, attrOffset + 4)
                                val rawValueIdx = readI32Le(data, attrOffset + 8)
                                val valueType = data[attrOffset + 15].toInt() and 0xFF
                                val valueData = readI32Le(data, attrOffset + 16)
                                val attrName = pool.getString(attrNameIdx).orEmpty()
                                val attrResId = if (attrNameIdx in resourceIds.indices) {
                                    resourceIds[attrNameIdx]
                                } else {
                                    0
                                }
                                val isAndroidNs = attrNamespaceUri == ANDROID_XML_NAMESPACE
                                when {
                                    isAndroidNs &&
                                        (attrResId == ATTR_RES_ID_IS_SPLIT_REQUIRED || attrName == "isSplitRequired") -> {
                                        if (extractAttrBoolean(pool, rawValueIdx, valueType, valueData)) {
                                            return BinaryManifestInspection(
                                                error = "下载文件校验失败：安装包为非独立基础包 APK（application isSplitRequired=true），无法独立安装"
                                            )
                                        }
                                    }

                                    isAndroidNs &&
                                        (attrResId == ATTR_RES_ID_DEBUGGABLE || attrName == "debuggable") -> {
                                        if (extractAttrBoolean(pool, rawValueIdx, valueType, valueData)) {
                                            isDebuggable = true
                                        }
                                    }
                                }
                            }
                        } else if (elementDepth == 1 && sawManifest && elemName == "uses-sdk") {
                            // Match AOSP ApkLiteParseUtils + FrameworkParsingPackageUtils + ParsingPackageUtils:
                            // match <uses-sdk> by local element name and enforce strict Android namespace checks
                            // on android:minSdkVersion and android:targetSdkVersion. android:maxSdkVersion is
                            // recorded when valid and tolerated without rejecting normal APKs (AOSP only enforces
                            // maxSdkVersion for APEX packages).
                            inUsesSdkElement = true
                            for (i in 0 until attrCount) {
                                val attrOffset = (attrsBaseLong + i.toLong() * attrSize.toLong()).toInt()
                                val attrNsIdx = readI32Le(data, attrOffset)
                                val attrNamespaceUri = if (attrNsIdx >= 0) {
                                    pool.getString(attrNsIdx)
                                        ?: return BinaryManifestInspection(error = invalidManifestErr)
                                } else {
                                    ""
                                }
                                val attrNameIdx = readI32Le(data, attrOffset + 4)
                                val rawValueIdx = readI32Le(data, attrOffset + 8)
                                val valueType = data[attrOffset + 15].toInt() and 0xFF
                                val valueData = readI32Le(data, attrOffset + 16)
                                val attrName = pool.getString(attrNameIdx).orEmpty()
                                val attrResId = if (attrNameIdx in resourceIds.indices) {
                                    resourceIds[attrNameIdx]
                                } else {
                                    0
                                }
                                val isAndroidNs = attrNamespaceUri == ANDROID_XML_NAMESPACE
                                when {
                                    isAndroidNs &&
                                        (attrResId == ATTR_RES_ID_MIN_SDK_VERSION || attrName == "minSdkVersion") -> {
                                        when {
                                            valueType == AXML_TYPE_INT_DEC || valueType == AXML_TYPE_INT_HEX -> {
                                                if (valueData > 0) {
                                                    minSdkVersion = maxOf(minSdkVersion, valueData)
                                                }
                                            }

                                            valueType == AXML_TYPE_STRING ||
                                                (valueType == AXML_TYPE_NULL && rawValueIdx >= 0) -> {
                                                val rawStr = extractAttrString(
                                                    pool,
                                                    rawValueIdx,
                                                    valueType,
                                                    valueData
                                                )?.trim()
                                                if (rawStr.isNullOrEmpty()) {
                                                    return BinaryManifestInspection(
                                                        error = "下载文件校验失败：AndroidManifest.xml 的 minSdkVersion 属性为空，无法安装"
                                                    )
                                                }
                                                if (rawStr.all { it in '0'..'9' }) {
                                                    val parsedMin = rawStr.toIntOrNull()
                                                        ?: return BinaryManifestInspection(
                                                            error = "下载文件校验失败：AndroidManifest.xml 的 minSdkVersion 属性无效（$rawStr），无法安装"
                                                        )
                                                    if (parsedMin > 0) {
                                                        minSdkVersion = maxOf(minSdkVersion, parsedMin)
                                                    }
                                                } else {
                                                    val normalized = normalizeAospPreviewCodename(rawStr)
                                                    if (normalized.isEmpty()) {
                                                        return BinaryManifestInspection(
                                                            error = "下载文件校验失败：AndroidManifest.xml 的 minSdkVersion 预览代号无效（$rawStr），无法安装"
                                                        )
                                                    }
                                                    if (minSdkCodename != null &&
                                                        normalizeAospPreviewCodename(minSdkCodename) != normalized
                                                    ) {
                                                        return BinaryManifestInspection(
                                                            error = "下载文件校验失败：AndroidManifest.xml 包含冲突的预览版 minSdkVersion 代号（$minSdkCodename / $rawStr），无法安装"
                                                        )
                                                    }
                                                    minSdkCodename = rawStr
                                                }
                                            }

                                            else -> {
                                                return BinaryManifestInspection(
                                                    error = "下载文件校验失败：AndroidManifest.xml 的 minSdkVersion 属性无法解析（type=0x${valueType.toString(16)}），无法安装"
                                                )
                                            }
                                        }
                                    }

                                    isAndroidNs &&
                                        (attrResId == ATTR_RES_ID_TARGET_SDK_VERSION || attrName == "targetSdkVersion") -> {
                                        when {
                                            valueType == AXML_TYPE_INT_DEC || valueType == AXML_TYPE_INT_HEX -> {
                                                targetSdkVersion = targetSdkVersion?.let { minOf(it, valueData) }
                                                    ?: valueData
                                            }

                                            valueType == AXML_TYPE_STRING ||
                                                (valueType == AXML_TYPE_NULL && rawValueIdx >= 0) -> {
                                                val rawStr = extractAttrString(
                                                    pool,
                                                    rawValueIdx,
                                                    valueType,
                                                    valueData
                                                )?.trim()
                                                if (rawStr.isNullOrEmpty()) {
                                                    return BinaryManifestInspection(
                                                        error = "下载文件校验失败：AndroidManifest.xml 的 targetSdkVersion 属性为空，无法安装"
                                                    )
                                                }
                                                val isSignedDecimalInt =
                                                    (rawStr.startsWith('-') && rawStr.length > 1 && rawStr.drop(1).all { it in '0'..'9' }) ||
                                                        rawStr.all { it in '0'..'9' }
                                                if (isSignedDecimalInt) {
                                                    val parsedTarget = rawStr.toIntOrNull()
                                                        ?: return BinaryManifestInspection(
                                                            error = "下载文件校验失败：AndroidManifest.xml 的 targetSdkVersion 属性无效（$rawStr），无法安装"
                                                        )
                                                    targetSdkVersion = targetSdkVersion?.let { minOf(it, parsedTarget) }
                                                        ?: parsedTarget
                                                } else {
                                                    val normalized = normalizeAospPreviewCodename(rawStr)
                                                    if (normalized.isEmpty()) {
                                                        return BinaryManifestInspection(
                                                            error = "下载文件校验失败：AndroidManifest.xml 的 targetSdkVersion 预览代号无效（$rawStr），无法安装"
                                                        )
                                                    }
                                                    if (targetSdkCodename != null &&
                                                        normalizeAospPreviewCodename(targetSdkCodename) != normalized
                                                    ) {
                                                        return BinaryManifestInspection(
                                                            error = "下载文件校验失败：AndroidManifest.xml 包含冲突的预览版 targetSdkVersion 代号（$targetSdkCodename / $rawStr），无法安装"
                                                        )
                                                    }
                                                    targetSdkCodename = rawStr
                                                }
                                            }

                                            else -> {
                                                return BinaryManifestInspection(
                                                    error = "下载文件校验失败：AndroidManifest.xml 的 targetSdkVersion 属性无法解析（type=0x${valueType.toString(16)}），无法安装"
                                                )
                                            }
                                        }
                                    }

                                    isAndroidNs &&
                                        (attrResId == ATTR_RES_ID_MAX_SDK_VERSION || attrName == "maxSdkVersion") -> {
                                        when {
                                            valueType == AXML_TYPE_INT_DEC || valueType == AXML_TYPE_INT_HEX -> {
                                                if (valueData > 0) {
                                                    maxSdkVersion = maxSdkVersion?.let { minOf(it, valueData) }
                                                        ?: valueData
                                                }
                                            }

                                            valueType == AXML_TYPE_STRING ||
                                                (valueType == AXML_TYPE_NULL && rawValueIdx >= 0) -> {
                                                val rawStr = extractAttrString(
                                                    pool,
                                                    rawValueIdx,
                                                    valueType,
                                                    valueData
                                                )?.trim()
                                                if (!rawStr.isNullOrEmpty() && rawStr.all { it in '0'..'9' }) {
                                                    val parsedMax = rawStr.toIntOrNull()
                                                    if (parsedMax != null && parsedMax > 0) {
                                                        maxSdkVersion = maxSdkVersion?.let { minOf(it, parsedMax) }
                                                            ?: parsedMax
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        } else if (elementDepth == 2 && inUsesSdkElement && elemName == "extension-sdk") {
                            // Match AOSP ParsingPackageUtils#parseUsesSdk (Android 11+ / API 30+) vs
                            // Android 9/10 PackageParser (API 28/29 skips all child subtrees inside
                            // <uses-sdk>): store any <extension-sdk> semantic/attribute error in
                            // `extensionSdkError` so API 28/29 ignores <extension-sdk> children while
                            // API 30+ strictly enforces valid android:sdkVersion (>= 30) and
                            // android:minExtensionVersion (>= 0) under the Android XML namespace.
                            var extSdkVersion: Int? = null
                            var minExtVersion: Int? = null
                            var extElemError: String? = null
                            fun recordExtElemError(msg: String) {
                                if (extElemError == null) extElemError = msg
                                if (extensionSdkError == null) extensionSdkError = msg
                            }
                            for (i in 0 until attrCount) {
                                val attrOffset = (attrsBaseLong + i.toLong() * attrSize.toLong()).toInt()
                                val attrNsIdx = readI32Le(data, attrOffset)
                                val attrNamespaceUri = if (attrNsIdx >= 0) {
                                    pool.getString(attrNsIdx)
                                        ?: return BinaryManifestInspection(error = invalidManifestErr)
                                } else {
                                    ""
                                }
                                val attrNameIdx = readI32Le(data, attrOffset + 4)
                                val rawValueIdx = readI32Le(data, attrOffset + 8)
                                val valueType = data[attrOffset + 15].toInt() and 0xFF
                                val valueData = readI32Le(data, attrOffset + 16)
                                val attrName = pool.getString(attrNameIdx).orEmpty()
                                val attrResId = if (attrNameIdx in resourceIds.indices) {
                                    resourceIds[attrNameIdx]
                                } else {
                                    0
                                }
                                val isAndroidNs = attrNamespaceUri == ANDROID_XML_NAMESPACE
                                when {
                                    isAndroidNs &&
                                        (attrResId == ATTR_RES_ID_EXTENSION_SDK_VERSION || attrName == "sdkVersion") -> {
                                        val parsedSdk: Int? = when {
                                            valueType == AXML_TYPE_INT_DEC || valueType == AXML_TYPE_INT_HEX -> valueData
                                            valueType == AXML_TYPE_REFERENCE -> {
                                                val resolved = resolveIntResource?.invoke(valueData)
                                                if (resolved == null) {
                                                    recordExtElemError(
                                                        "下载文件校验失败：AndroidManifest.xml 的 <extension-sdk> sdkVersion 资源引用无法解析（resId=0x${valueData.toUInt().toString(16)}），无法安装"
                                                    )
                                                }
                                                resolved
                                            }
                                            valueType == AXML_TYPE_STRING ||
                                                (valueType == AXML_TYPE_NULL && rawValueIdx >= 0) -> {
                                                val rawStr = extractAttrString(
                                                    pool,
                                                    rawValueIdx,
                                                    valueType,
                                                    valueData
                                                )?.trim()
                                                val parsed = if (!rawStr.isNullOrEmpty() && rawStr.all { it in '0'..'9' }) {
                                                    rawStr.toIntOrNull()
                                                } else {
                                                    null
                                                }
                                                if (parsed == null) {
                                                    recordExtElemError(
                                                        "下载文件校验失败：AndroidManifest.xml 的 <extension-sdk> sdkVersion 属性无效（${rawStr.orEmpty()}），无法安装"
                                                    )
                                                }
                                                parsed
                                            }
                                            else -> {
                                                recordExtElemError(
                                                    "下载文件校验失败：AndroidManifest.xml 的 <extension-sdk> sdkVersion 属性无法解析（type=0x${valueType.toString(16)}），无法安装"
                                                )
                                                null
                                            }
                                        }
                                        if (parsedSdk != null) {
                                            if (parsedSdk <= 0) {
                                                recordExtElemError(
                                                    "下载文件校验失败：AndroidManifest.xml 的 <extension-sdk> sdkVersion 属性无效（$parsedSdk），无法安装"
                                                )
                                            } else {
                                                extSdkVersion = parsedSdk
                                            }
                                        }
                                    }

                                    isAndroidNs &&
                                        (attrResId == ATTR_RES_ID_MIN_EXTENSION_VERSION || attrName == "minExtensionVersion") -> {
                                        val parsedMinExt: Int? = when {
                                            valueType == AXML_TYPE_INT_DEC || valueType == AXML_TYPE_INT_HEX -> valueData
                                            valueType == AXML_TYPE_REFERENCE -> {
                                                val resolved = resolveIntResource?.invoke(valueData)
                                                if (resolved == null) {
                                                    recordExtElemError(
                                                        "下载文件校验失败：AndroidManifest.xml 的 <extension-sdk> minExtensionVersion 资源引用无法解析（resId=0x${valueData.toUInt().toString(16)}），无法安装"
                                                    )
                                                }
                                                resolved
                                            }
                                            valueType == AXML_TYPE_STRING ||
                                                (valueType == AXML_TYPE_NULL && rawValueIdx >= 0) -> {
                                                val rawStr = extractAttrString(
                                                    pool,
                                                    rawValueIdx,
                                                    valueType,
                                                    valueData
                                                )?.trim()
                                                val parsed = if (!rawStr.isNullOrEmpty() && rawStr.all { it in '0'..'9' }) {
                                                    rawStr.toIntOrNull()
                                                } else {
                                                    null
                                                }
                                                if (parsed == null) {
                                                    recordExtElemError(
                                                        "下载文件校验失败：AndroidManifest.xml 的 <extension-sdk> minExtensionVersion 属性无效（${rawStr.orEmpty()}），无法安装"
                                                    )
                                                }
                                                parsed
                                            }
                                            else -> {
                                                recordExtElemError(
                                                    "下载文件校验失败：AndroidManifest.xml 的 <extension-sdk> minExtensionVersion 属性无法解析（type=0x${valueType.toString(16)}），无法安装"
                                                )
                                                null
                                            }
                                        }
                                        if (parsedMinExt != null) {
                                            if (parsedMinExt < 0) {
                                                recordExtElemError(
                                                    "下载文件校验失败：AndroidManifest.xml 的 <extension-sdk> minExtensionVersion 属性无效（$parsedMinExt），无法安装"
                                                )
                                            } else {
                                                minExtVersion = parsedMinExt
                                            }
                                        }
                                    }
                                }
                            }
                            if (extElemError == null) {
                                if (extSdkVersion == null) {
                                    recordExtElemError(
                                        "下载文件校验失败：AndroidManifest.xml 的 <extension-sdk> 缺少有效的 android:sdkVersion 属性，无法安装"
                                    )
                                } else if (minExtVersion == null) {
                                    recordExtElemError(
                                        "下载文件校验失败：AndroidManifest.xml 的 <extension-sdk> 缺少有效的 android:minExtensionVersion 属性，无法安装"
                                    )
                                } else {
                                    requiredExtensionSdks[extSdkVersion] =
                                        maxOf(requiredExtensionSdks[extSdkVersion] ?: 0, minExtVersion)
                                }
                            }
                        }
                        elementDepth++
                    }

                    RES_XML_END_ELEMENT_TYPE -> {
                        elementDepth = (elementDepth - 1).coerceAtLeast(0)
                        if (elementDepth <= 1) {
                            inUsesSdkElement = false
                        }
                    }
                }

                offset = chunkEnd
            }

            if (!sawManifest) {
                return BinaryManifestInspection(
                    error = "下载文件校验失败：AndroidManifest.xml 缺少 <manifest> 根节点，无法安装"
                )
            }
            if (!sawManifestPackageAttr || !isValidAndroidPackageName(manifestPackageName)) {
                return BinaryManifestInspection(
                    error = "下载文件校验失败：AndroidManifest.xml 缺少有效的 package 属性，无法安装"
                )
            }
            if (!sawApplication) {
                return BinaryManifestInspection(
                    error = "下载文件校验失败：AndroidManifest.xml 缺少 <application> 节点（可能为配置分包 APK），无法独立安装"
                )
            }
            return BinaryManifestInspection(
                error = null,
                packageName = manifestPackageName,
                isDebuggable = isDebuggable,
                minSdkVersion = minSdkVersion,
                minSdkCodename = minSdkCodename,
                targetSdkVersion = targetSdkVersion,
                targetSdkCodename = targetSdkCodename,
                maxSdkVersion = maxSdkVersion,
                requiredExtensionSdks = if (requiredExtensionSdks.isEmpty()) emptyMap() else requiredExtensionSdks,
                extensionSdkError = extensionSdkError
            )
        }

        /**
         * Parses Android Binary XML (`AXML`) `AndroidManifest.xml` to verify that the APK is a valid
         * standalone package (not a configuration/ABI/feature split APK or split-requiring base APK).
         * Returns `null` when valid, or a descriptive error message when rejected.
         */
        internal fun validateBinaryAndroidManifest(data: ByteArray): String? =
            inspectBinaryAndroidManifest(data).error

        /**
         * Literal AOSP `libs/androidfw/ApkParsing.cpp` `isFilenameSafe` character check on a
         * single filename component (where `'/'` is already excluded by splitting on `lastSlash`):
         * non-empty and every character in `[A-Za-z0-9+,-.=_]`.
         */
        internal fun isAospFilenameSafe(fileName: String): Boolean {
            if (fileName.isEmpty()) return false
            return fileName.all { c ->
                (c in 'a'..'z') || (c in 'A'..'Z') || (c in '0'..'9') ||
                    c == '+' || c == ',' || c == '-' || c == '.' || c == '=' || c == '_'
            }
        }

        /**
         * Matches Android AOSP `libs/androidfw/ApkParsing.cpp` (`IsFilenameSafe`) for a single
         * path segment (rejecting empty segments, `"."`, and `".."`): allows `[a-zA-Z0-9+,-.=_]`.
         */
        internal fun isValidAospSafeSegment(segment: String): Boolean {
            if (segment.isEmpty() || segment == "." || segment == "..") return false
            return isAospFilenameSafe(segment)
        }

        /**
         * Matches Android AOSP `libs/androidfw/ApkParsing.cpp` (`IsFilenameSafe`) +
         * `NativeLibraryHelper.cpp` native library filename filtering:
         * requires exact lowercase `"lib"` prefix, exact lowercase `".so"` suffix, length >= 6
         * (allowing `"lib.so"`, since AOSP's minimum length check applies to the full ZIP entry
         * path `lib/<abi>/lib.so` >= 14 bytes), and AOSP safe filename chars `[a-zA-Z0-9+,-.=_]`.
         */
        internal fun isValidAospNativeLibraryFileName(fileName: String): Boolean {
            if (fileName.length < 6) return false // "lib" (3) + ".so" (3); AOSP min-length check is on full path
            if (!fileName.startsWith("lib") || !fileName.endsWith(".so")) return false
            return isValidAospSafeSegment(fileName)
        }

        /**
         * Literal AOSP `libs/androidfw/ApkParsing.cpp` (`ValidLibraryPathLastSlash`) rule:
         * - Full entry path UTF-8 byte length >= 14 (`"lib/"` + 2 + `"/lib"` + 1 + `".so"`,
         *   matching AOSP `std::string_view::size()` in UTF-8 bytes rather than UTF-16 code units),
         *   starting with `"lib/"`.
         * - Exactly one `'/'` at or after index 4 (`lastSlash >= 4`, `lastSlash + 1 < entryPath.length`,
         *   and `entryPath.indexOf('/', startIndex = 4) == lastSlash`), preserving empty `<abi>` (`""`)
         *   for paths like `lib//libnormal.so` exactly as AOSP `ApkParsing.cpp` & `aapt2` do.
         * - Basename must satisfy [isAospFilenameSafe].
         * - When [isDebuggable] is `false`, basename must start with `"lib"` and end with `".so"`;
         *   when [isDebuggable] is `true`, any safe filename (such as `wrap.sh` or `gdbserver`)
         *   qualifies as a native payload under `lib/<abi>/`.
         * - Returns the raw `<abi>` directory segment verbatim (including `""` and non-ASCII UTF-8 ABIs).
         */
        internal fun extractAospNativeLibraryAbi(entryPath: String, isDebuggable: Boolean): String? {
            if (!entryPath.startsWith("lib/")) return null
            if (entryPath.toByteArray(Charsets.UTF_8).size < AOSP_MIN_NATIVE_LIB_PATH_LENGTH) return null
            val lastSlash = entryPath.lastIndexOf('/')
            if (lastSlash < 4 || lastSlash + 1 >= entryPath.length) return null
            if (entryPath.indexOf('/', startIndex = 4) != lastSlash) return null
            val fileName = entryPath.substring(lastSlash + 1)
            if (!isAospFilenameSafe(fileName)) return null
            if (!isDebuggable && (!fileName.startsWith("lib") || !fileName.endsWith(".so"))) {
                return null
            }
            return entryPath.substring(4, lastSlash)
        }

        /**
         * Inspects the raw ZIP Central Directory and Local File Header storage layout and entry
         * identity of [entryName] in [file] using a bounded [RandomAccessFile] pass (supporting
         * standard ZIP, APK Signing Block v2/v3/v3.1, and ZIP64 records), matching AOSP
         * `system/core/libziparchive/zip_archive.cc`.
         *
         * Java's `ZipFile` / `ZipEntry` hides duplicate Central Directory entries, skips raw Local
         * File Header filename validation, and exposes only the Central Directory extra field,
         * whereas `aapt2` and `zipalign` write alignment padding into the **Local File Header**
         * extra field (leaving Central Directory extra length 0). This method walks the entire
         * Central Directory comparing raw UTF-8 filename bytes, rejects duplicate exact entries
         * (`matchCount > 1`, matching `libziparchive`'s `kDuplicateEntry` error even when every
         * duplicate is `STORED` and 4-byte aligned), reads the Local File Header directly at
         * `localHeaderOffset` to verify signature, raw filename length & byte-for-byte match at
         * `localHeaderOffset + 30`, compression method / encryption / CRC32 & size consistency,
         * and computes exact `dataOffset = localHeaderOffset + 30 + localNameLen + localExtraLen`.
         *
         * Returns `null` when [entryName] is not present in a valid Central Directory; otherwise
         * returns the entry's [ZipEntryStorageLayout] (with non-null `error` on any structural or
         * identity violation).
         */
        internal fun inspectZipEntryStorageLayout(
            file: File,
            entryName: String
        ): ZipEntryStorageLayout? {
            fun malformed(reason: String): ZipEntryStorageLayout = ZipEntryStorageLayout(
                centralMethod = -1,
                localMethod = -1,
                dataOffset = -1L,
                compressedSize = -1L,
                uncompressedSize = -1L,
                error = reason
            )

            val expectedNameBytes = entryName.toByteArray(Charsets.UTF_8)
            return try {
                RandomAccessFile(file, "r").use { raf ->
                    val fileLength = raf.length()
                    if (fileLength < ZIP_EOCD_MIN_SIZE.toLong()) {
                        return malformed("ZIP 文件长度不足（$fileLength 字节）")
                    }

                    val maxSearchLen = minOf(
                        fileLength,
                        (ZIP_EOCD_MIN_SIZE + ZIP_MAX_COMMENT_SIZE).toLong()
                    ).toInt()
                    val tailStart = fileLength - maxSearchLen.toLong()
                    val tail = ByteArray(maxSearchLen)
                    raf.seek(tailStart)
                    raf.readFully(tail)

                    var eocdIndex = -1
                    for (i in (maxSearchLen - ZIP_EOCD_MIN_SIZE) downTo 0) {
                        if (readU32Le(tail, i) == ZIP_EOCD_SIGNATURE) {
                            val commentLen = readU16Le(tail, i + 20)
                            if (i + ZIP_EOCD_MIN_SIZE + commentLen == maxSearchLen) {
                                eocdIndex = i
                                break
                            }
                        }
                    }
                    if (eocdIndex < 0) {
                        return malformed("未找到有效的 ZIP EOCD 记录")
                    }

                    val eocdOffset = tailStart + eocdIndex.toLong()
                    val diskNum = readU16Le(tail, eocdIndex + 4)
                    val cdStartDisk = readU16Le(tail, eocdIndex + 6)
                    val diskEntries = readU16Le(tail, eocdIndex + 8)
                    val totalEntries = readU16Le(tail, eocdIndex + 10)
                    var cdSize = readU32Le(tail, eocdIndex + 12)
                    var cdOffset = readU32Le(tail, eocdIndex + 16)

                    val needsZip64Eocd = diskNum == ZIP_U16_SENTINEL ||
                        cdStartDisk == ZIP_U16_SENTINEL ||
                        diskEntries == ZIP_U16_SENTINEL ||
                        totalEntries == ZIP_U16_SENTINEL ||
                        cdSize == ZIP_U32_SENTINEL ||
                        cdOffset == ZIP_U32_SENTINEL

                    var effectiveDiskNum = diskNum.toLong()
                    var effectiveCdStartDisk = cdStartDisk.toLong()
                    var resolvedCdSize = cdSize != ZIP_U32_SENTINEL
                    var resolvedCdOffset = cdOffset != ZIP_U32_SENTINEL

                    if (needsZip64Eocd && eocdOffset >= ZIP64_EOCD_LOCATOR_SIZE.toLong()) {
                        val locatorOffset = eocdOffset - ZIP64_EOCD_LOCATOR_SIZE.toLong()
                        val locator = ByteArray(ZIP64_EOCD_LOCATOR_SIZE)
                        raf.seek(locatorOffset)
                        raf.readFully(locator)
                        if (readU32Le(locator, 0) == ZIP64_EOCD_LOCATOR_SIGNATURE) {
                            val zip64EocdDisk = readU32Le(locator, 4)
                            val zip64EocdOffset = readI64Le(locator, 8)
                            val zip64TotalDisks = readU32Le(locator, 16)
                            if (zip64EocdDisk != 0L || (zip64TotalDisks != 0L && zip64TotalDisks != 1L)) {
                                return malformed("不支持多分卷 ZIP64 归档")
                            }
                            if (zip64EocdOffset < 0L ||
                                zip64EocdOffset > locatorOffset - ZIP64_EOCD_MIN_SIZE.toLong()
                            ) {
                                return malformed("ZIP64 EOCD 偏移越界（offset=$zip64EocdOffset）")
                            }
                            val zip64Eocd = ByteArray(ZIP64_EOCD_MIN_SIZE)
                            raf.seek(zip64EocdOffset)
                            raf.readFully(zip64Eocd)
                            if (readU32Le(zip64Eocd, 0) != ZIP64_EOCD_SIGNATURE) {
                                return malformed("ZIP64 EOCD 签名无效")
                            }
                            val zip64RecordSize = readI64Le(zip64Eocd, 4)
                            if (zip64RecordSize < 44L ||
                                zip64RecordSize > locatorOffset - zip64EocdOffset - 12L
                            ) {
                                return malformed("ZIP64 EOCD 长度越界（size=$zip64RecordSize）")
                            }
                            if (diskNum == ZIP_U16_SENTINEL) {
                                effectiveDiskNum = readU32Le(zip64Eocd, 16)
                            }
                            if (cdStartDisk == ZIP_U16_SENTINEL) {
                                effectiveCdStartDisk = readU32Le(zip64Eocd, 20)
                            }
                            if (cdSize == ZIP_U32_SENTINEL) {
                                cdSize = readI64Le(zip64Eocd, 40)
                                resolvedCdSize = true
                            }
                            if (cdOffset == ZIP_U32_SENTINEL) {
                                cdOffset = readI64Le(zip64Eocd, 48)
                                resolvedCdOffset = true
                            }
                        }
                    }

                    if (!resolvedCdSize || !resolvedCdOffset) {
                        return malformed("缺少有效的 ZIP64 EOCD 记录")
                    }
                    if (effectiveDiskNum != 0L || effectiveCdStartDisk != 0L) {
                        return malformed("不支持多分卷 ZIP 归档")
                    }
                    if (cdOffset < 0L || cdSize < 0L || cdOffset > eocdOffset || cdSize > eocdOffset - cdOffset) {
                        return malformed("ZIP 中央目录偏移或长度越界（offset=$cdOffset, size=$cdSize）")
                    }

                    val cdEnd = cdOffset + cdSize
                    var cdPos = cdOffset
                    val cdBuf = ByteArray(ZIP_CD_READ_BUFFER_BYTES)
                    var bufPos = 0
                    var bufLen = 0
                    raf.seek(cdOffset)

                    fun remainingBytes(): Long = (bufLen - bufPos).toLong() + (cdEnd - cdPos)

                    fun readExact(dest: ByteArray, length: Int): Boolean {
                        var written = 0
                        while (written < length) {
                            if (bufPos >= bufLen) {
                                val rem = cdEnd - cdPos
                                if (rem <= 0L) return false
                                val toRead = minOf(rem, cdBuf.size.toLong()).toInt()
                                raf.readFully(cdBuf, 0, toRead)
                                cdPos += toRead.toLong()
                                bufPos = 0
                                bufLen = toRead
                            }
                            val copy = minOf(bufLen - bufPos, length - written)
                            System.arraycopy(cdBuf, bufPos, dest, written, copy)
                            bufPos += copy
                            written += copy
                        }
                        return true
                    }

                    fun skipExact(count: Long): Boolean {
                        var left = count
                        while (left > 0L) {
                            val avail = (bufLen - bufPos).toLong()
                            if (avail > 0L) {
                                val take = minOf(avail, left).toInt()
                                bufPos += take
                                left -= take.toLong()
                            } else {
                                val rem = cdEnd - cdPos
                                if (left > rem) return false
                                cdPos += left
                                raf.seek(cdPos)
                                left = 0L
                            }
                        }
                        return true
                    }

                    val cdHeader = ByteArray(ZIP_CEN_HEADER_SIZE)
                    val nameBuf = ByteArray(expectedNameBytes.size)
                    var matchCount = 0
                    var firstMatch: MatchedCdEntry? = null

                    while (remainingBytes() > 0L) {
                        if (!readExact(cdHeader, ZIP_CEN_HEADER_SIZE)) {
                            return malformed("ZIP 中央目录记录截断")
                        }
                        if (readU32Le(cdHeader, 0) != ZIP_CEN_SIGNATURE) {
                            return malformed("ZIP 中央目录记录签名无效")
                        }
                        val gpFlag = readU16Le(cdHeader, 8)
                        val cdMethod = readU16Le(cdHeader, 10)
                        val crc32 = readU32Le(cdHeader, 16)
                        var compressedSize = readU32Le(cdHeader, 20)
                        var uncompressedSize = readU32Le(cdHeader, 24)
                        val nameLen = readU16Le(cdHeader, 28)
                        val cdExtraLen = readU16Le(cdHeader, 30)
                        val commentLen = readU16Le(cdHeader, 32)
                        var diskStart = readU16Le(cdHeader, 34)
                        var localHeaderOffset = readU32Le(cdHeader, 42)

                        val varLenTotal = nameLen.toLong() + cdExtraLen.toLong() + commentLen.toLong()
                        if (remainingBytes() < varLenTotal) {
                            return malformed("ZIP 中央目录变长字段越界")
                        }

                        if (nameLen != expectedNameBytes.size) {
                            if (!skipExact(varLenTotal)) {
                                return malformed("跳过 ZIP 中央目录条目失败")
                            }
                            continue
                        }

                        if (!readExact(nameBuf, nameLen)) {
                            return malformed("读取 ZIP 条目名称失败")
                        }
                        if (!nameBuf.contentEquals(expectedNameBytes)) {
                            if (!skipExact(cdExtraLen.toLong() + commentLen.toLong())) {
                                return malformed("跳过 ZIP 条目扩展区失败")
                            }
                            continue
                        }

                        matchCount += 1
                        if (matchCount > 1) {
                            if (!skipExact(cdExtraLen.toLong() + commentLen.toLong())) {
                                return malformed("跳过重复 ZIP 条目扩展区失败")
                            }
                            continue
                        }

                        var needsUncomp = uncompressedSize == ZIP_U32_SENTINEL
                        var needsComp = compressedSize == ZIP_U32_SENTINEL
                        var needsOffset = localHeaderOffset == ZIP_U32_SENTINEL
                        var needsDisk = diskStart == ZIP_U16_SENTINEL

                        if (needsUncomp || needsComp || needsOffset || needsDisk) {
                            if (cdExtraLen > 0) {
                                val cdExtra = ByteArray(cdExtraLen)
                                if (!readExact(cdExtra, cdExtraLen)) {
                                    return malformed("读取 ZIP64 中央目录扩展区失败")
                                }
                                var extraPos = 0
                                while (extraPos + 4 <= cdExtraLen) {
                                    val headerId = readU16Le(cdExtra, extraPos)
                                    val dataSize = readU16Le(cdExtra, extraPos + 2)
                                    val dataStart = extraPos + 4
                                    val dataEnd = dataStart + dataSize
                                    if (dataEnd > cdExtraLen) break
                                    if (headerId == ZIP64_EXTRA_HEADER_ID) {
                                        var fieldPos = dataStart
                                        if (needsUncomp) {
                                            if (fieldPos + 8 > dataEnd) {
                                                return malformed("ZIP64 扩展区缺少未压缩大小")
                                            }
                                            uncompressedSize = readI64Le(cdExtra, fieldPos)
                                            fieldPos += 8
                                            needsUncomp = false
                                        }
                                        if (needsComp) {
                                            if (fieldPos + 8 > dataEnd) {
                                                return malformed("ZIP64 扩展区缺少压缩大小")
                                            }
                                            compressedSize = readI64Le(cdExtra, fieldPos)
                                            fieldPos += 8
                                            needsComp = false
                                        }
                                        if (needsOffset) {
                                            if (fieldPos + 8 > dataEnd) {
                                                return malformed("ZIP64 扩展区缺少本地文件头偏移")
                                            }
                                            localHeaderOffset = readI64Le(cdExtra, fieldPos)
                                            fieldPos += 8
                                            needsOffset = false
                                        }
                                        if (needsDisk) {
                                            if (fieldPos + 4 > dataEnd) {
                                                return malformed("ZIP64 扩展区缺少分卷编号")
                                            }
                                            val resolvedDisk = readU32Le(cdExtra, fieldPos)
                                            diskStart = if (resolvedDisk == 0L) 0 else -1
                                            needsDisk = false
                                        }
                                        break
                                    }
                                    extraPos = dataEnd
                                }
                            }
                            if (needsUncomp || needsComp || needsOffset || needsDisk) {
                                return malformed("ZIP64 哨兵字段未在中央目录扩展区中完整解析")
                            }
                        } else if (cdExtraLen > 0) {
                            if (!skipExact(cdExtraLen.toLong())) {
                                return malformed("跳过 ZIP 中央目录扩展区失败")
                            }
                        }

                        if (commentLen > 0 && !skipExact(commentLen.toLong())) {
                            return malformed("跳过 ZIP 条目注释失败")
                        }

                        firstMatch = MatchedCdEntry(
                            gpFlag = gpFlag,
                            cdMethod = cdMethod,
                            crc32 = crc32,
                            compressedSize = compressedSize,
                            uncompressedSize = uncompressedSize,
                            localHeaderOffset = localHeaderOffset,
                            diskStart = diskStart
                        )
                    }

                    if (matchCount == 0) {
                        return null
                    }
                    if (matchCount > 1) {
                        return malformed(
                            "下载文件校验失败：安装包包含重复的 $entryName ZIP 条目（count=$matchCount），Android 安装器将拒绝安装"
                        )
                    }

                    val match = firstMatch!!
                    when {
                        match.diskStart != 0 -> malformed("条目位于非首分卷（disk=${match.diskStart}）")
                        (match.gpFlag and ZIP_GP_FLAG_ENCRYPTED) != 0 -> malformed("条目已加密，无法直接内存映射")
                        match.compressedSize < 0L || match.uncompressedSize < 0L ->
                            malformed("条目大小无效（compressed=${match.compressedSize}, uncompressed=${match.uncompressedSize}）")
                        match.localHeaderOffset < 0L ||
                            match.localHeaderOffset > cdOffset - ZIP_LOC_HEADER_SIZE.toLong() ->
                            malformed("本地文件头偏移越界（offset=${match.localHeaderOffset}）")
                        else -> {
                            val lfh = ByteArray(ZIP_LOC_HEADER_SIZE)
                            raf.seek(match.localHeaderOffset)
                            raf.readFully(lfh)
                            if (readU32Le(lfh, 0) != ZIP_LOC_SIGNATURE) {
                                malformed("本地文件头签名无效（offset=${match.localHeaderOffset}）")
                            } else {
                                val lfhGpFlag = readU16Le(lfh, 6)
                                val localMethod = readU16Le(lfh, 8)
                                val lfhCrc32 = readU32Le(lfh, 14)
                                val lfhCompressedSize = readU32Le(lfh, 18)
                                val lfhUncompressedSize = readU32Le(lfh, 22)
                                val localNameLen = readU16Le(lfh, 26)
                                val localExtraLen = readU16Le(lfh, 28)
                                val localNameOffset = match.localHeaderOffset + ZIP_LOC_HEADER_SIZE.toLong()
                                val dataOffset = localNameOffset +
                                    localNameLen.toLong() +
                                    localExtraLen.toLong()

                                if ((lfhGpFlag and ZIP_GP_FLAG_ENCRYPTED) != 0) {
                                    malformed("本地文件头标记条目已加密，无法直接内存映射")
                                } else if (localNameLen != expectedNameBytes.size) {
                                    malformed(
                                        "下载文件校验失败：安装包中 $entryName 的 ZIP 本地文件头名称与中央目录不一致，Android 安装器将拒绝安装"
                                    )
                                } else if (localNameOffset > cdOffset - localNameLen.toLong()) {
                                    malformed("本地文件头名称区越界（offset=$localNameOffset, nameLen=$localNameLen）")
                                } else {
                                    val localNameBytes = ByteArray(localNameLen)
                                    raf.readFully(localNameBytes)
                                    when {
                                        !localNameBytes.contentEquals(expectedNameBytes) ->
                                            malformed(
                                                "下载文件校验失败：安装包中 $entryName 的 ZIP 本地文件头名称与中央目录不一致，Android 安装器将拒绝安装"
                                            )
                                        dataOffset < 0L || dataOffset > cdOffset ||
                                            match.compressedSize > cdOffset - dataOffset ->
                                            malformed("条目数据区越界（dataOffset=$dataOffset, compressedSize=${match.compressedSize}）")
                                        match.cdMethod != localMethod ->
                                            malformed("中央目录压缩方式（${match.cdMethod}）与本地文件头压缩方式（$localMethod）不一致")
                                        match.cdMethod != ZipEntry.STORED && match.cdMethod != ZipEntry.DEFLATED ->
                                            malformed("不支持的 ZIP 压缩方式（method=${match.cdMethod}）")
                                        match.cdMethod == ZipEntry.STORED &&
                                            match.compressedSize != match.uncompressedSize ->
                                            malformed("STORED 条目大小不一致（compressed=${match.compressedSize}, uncompressed=${match.uncompressedSize}）")
                                        (lfhGpFlag and ZIP_GP_FLAG_DATA_DESCRIPTOR) == 0 &&
                                            (lfhCrc32 != match.crc32 ||
                                                (lfhCompressedSize != ZIP_U32_SENTINEL && lfhCompressedSize != match.compressedSize) ||
                                                (lfhUncompressedSize != ZIP_U32_SENTINEL && lfhUncompressedSize != match.uncompressedSize)) ->
                                            malformed("本地文件头与中央目录的大小或 CRC32 不一致")
                                        else -> ZipEntryStorageLayout(
                                            centralMethod = match.cdMethod,
                                            localMethod = localMethod,
                                            dataOffset = dataOffset,
                                            compressedSize = match.compressedSize,
                                            uncompressedSize = match.uncompressedSize,
                                            error = null
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                malformed(e.message ?: e.javaClass.simpleName)
            }
        }

        /**
         * Validates that a downloaded APK is a readable ZIP archive containing a valid standalone
         * binary `AndroidManifest.xml` (rejecting configuration/feature/split APKs), satisfies
         * AOSP `libziparchive` entry identity rules unconditionally across all Android API levels
         * for `AndroidManifest.xml` and `resources.arsc` (rejecting duplicate Central Directory
         * entries, Local File Header raw filename mismatches, and CD/LFH header inconsistencies),
         * satisfies Android 11+ (`deviceSdkInt >= 30`) `resources.arsc` uncompressed (`STORED`)
         * and 4-byte Local File Header data-offset alignment rules when targeting API 30+, and,
         * when native payloads matching AOSP `ApkParsing.cpp` (`ValidLibraryPathLastSlash`,
         * honoring `android:debuggable="true"` for non-`.so` debug tools such as
         * `wrap.sh`/`gdbserver` and keeping raw `<abi>` directory names verbatim) are present, at
         * least one packaged ABI directory name matches an exact AOSP ABI string in [supportedAbis]
         * byte-for-byte without alias normalization. Returns `null` when valid, or an explanatory
         * error message.
         */
        internal fun validateApkArchive(
            file: File,
            supportedAbis: List<String> = deviceSupportedAbis(),
            deviceSdkInt: Int = deviceApiLevel(),
            deviceSdkCodename: String = deviceSdkCodename(),
            deviceActiveCodenames: Set<String>? = null,
            deviceExtensionVersion: (Int) -> Int? = { GithubReleaseUpdater.deviceExtensionVersion(it) },
            deviceResourcesSdkInt: Int? = null,
            expectedPackage: String? = null
        ): String? {
            if (!isValidApkFile(file)) {
                return "下载文件校验失败：文件为空或不是有效的 APK 安装包（ZIP Magic 校验未通过）"
            }
            val exactDeviceAbis = exactSupportedAbis(supportedAbis)
            val effectiveActiveCodenames = deviceActiveCodenames ?: if (deviceSdkCodename == deviceSdkCodename()) {
                deviceActiveCodenames()
            } else {
                activeCodenamesFromSingleCodename(deviceSdkCodename)
            }
            val effectiveResourcesSdkInt = deviceResourcesSdkInt
                ?: computeResourcesSdkInt(deviceSdkInt, effectiveActiveCodenames)
            val activeSummary = if (effectiveActiveCodenames.isEmpty()) {
                "REL"
            } else {
                effectiveActiveCodenames.joinToString(", ")
            }
            fun formatZipLayoutError(entryName: String, error: String): String {
                return if (error.startsWith("下载文件校验失败：")) {
                    error
                } else {
                    "下载文件校验失败：安装包 $entryName 压缩包结构异常（$error），无法安装"
                }
            }

            return try {
                ZipFile(file).use { zip ->
                    val manifestEntry = zip.getEntry(ANDROID_MANIFEST_ENTRY_NAME)
                        ?: return "下载文件校验失败：安装包缺少 AndroidManifest.xml，无法独立安装"
                    if (manifestEntry.isDirectory) {
                        return "下载文件校验失败：AndroidManifest.xml 条目无效，无法独立安装"
                    }
                    // Match AOSP libziparchive (zip_archive.cc): verify AndroidManifest.xml ZIP
                    // identity (no duplicate Central Directory entries, exact Local File Header
                    // raw filename match, CD/LFH header consistency) unconditionally across all
                    // Android API levels without requiring STORED or 4-byte alignment.
                    val manifestLayout = inspectZipEntryStorageLayout(file, ANDROID_MANIFEST_ENTRY_NAME)
                        ?: return "下载文件校验失败：无法校验安装包 $ANDROID_MANIFEST_ENTRY_NAME 的存储布局，无法安装"
                    if (manifestLayout.error != null) {
                        return formatZipLayoutError(ANDROID_MANIFEST_ENTRY_NAME, manifestLayout.error)
                    }

                    // Match AOSP libziparchive (zip_archive.cc): whenever resources.arsc is present,
                    // unconditionally verify entry identity (no duplicate CD entries, exact LFH raw
                    // filename match, CD/LFH header consistency) across ALL API levels and ALL
                    // targetSdkVersions before reading resources.arsc.
                    val arscEntry = zip.getEntry(RESOURCES_ARSC_ENTRY_NAME)
                    val arscLayout = if (arscEntry != null) {
                        if (arscEntry.isDirectory) {
                            return "下载文件校验失败：resources.arsc 条目无效，无法安装"
                        }
                        val layout = inspectZipEntryStorageLayout(file, RESOURCES_ARSC_ENTRY_NAME)
                            ?: return "下载文件校验失败：无法校验安装包 $RESOURCES_ARSC_ENTRY_NAME 的存储布局，无法安装"
                        if (layout.error != null) {
                            return formatZipLayoutError(RESOURCES_ARSC_ENTRY_NAME, layout.error)
                        }
                        layout
                    } else {
                        null
                    }

                    val manifestBytes = zip.getInputStream(manifestEntry).use { input ->
                        readEntryBytesLimited(input, MAX_MANIFEST_XML_BYTES)
                    } ?: return "下载文件校验失败：AndroidManifest.xml 体积异常，无法校验"

                    var arscLoaded = false
                    var cachedArscBytes: ByteArray? = null
                    val resolveIntResource: ((Int) -> Int?)? =
                        if (deviceSdkInt >= Build.VERSION_CODES.R) {
                            { resId ->
                                if (!arscLoaded) {
                                    arscLoaded = true
                                    if (arscEntry != null && !arscEntry.isDirectory) {
                                        cachedArscBytes = zip.getInputStream(arscEntry).use { input ->
                                            readEntryBytesLimited(input, MAX_RESOURCES_ARSC_BYTES)
                                        }
                                    }
                                }
                                val bytes = cachedArscBytes
                                if (bytes != null) {
                                    resolveApkIntegerResource(
                                        arscBytes = bytes,
                                        resId = resId,
                                        resourcesSdkInt = effectiveResourcesSdkInt,
                                        platformSdkInt = deviceSdkInt
                                    )
                                } else if (((resId ushr 24) and 0xFF) == 0x01) {
                                    resolveSystemIntegerResource(resId)
                                } else {
                                    null
                                }
                            }
                        } else {
                            null
                        }

                    val manifestInspection = inspectBinaryAndroidManifest(
                        data = manifestBytes,
                        resolveIntResource = resolveIntResource
                    )
                    if (manifestInspection.error != null) {
                        return manifestInspection.error
                    }
                    if (expectedPackage != null && expectedPackage != manifestInspection.packageName) {
                        return "下载文件校验失败：安装包与当前应用的包名不一致"
                    }

                    // Match AOSP FrameworkParsingPackageUtils#computeMinSdkVersion:
                    // preview codename minSdkVersion must match an active preview codename (after
                    // stripping any '.<fingerprint>' suffix); numeric minSdkVersion must be <= deviceSdkInt.
                    if (manifestInspection.minSdkCodename != null) {
                        if (!matchAospPreviewCodename(effectiveActiveCodenames, manifestInspection.minSdkCodename)) {
                            return "下载文件校验失败：安装包 minSdkVersion 要求预览版系统代号（${manifestInspection.minSdkCodename}），与当前设备系统（$activeSummary）不兼容，无法安装"
                        }
                    }
                    if (deviceSdkInt > 0 && manifestInspection.minSdkVersion > deviceSdkInt) {
                        return "下载文件校验失败：安装包最低系统版本要求（API ${manifestInspection.minSdkVersion}）高于当前设备系统版本（API $deviceSdkInt），无法安装"
                    }

                    // Match AOSP ApkLiteParseUtils + FrameworkParsingPackageUtils#computeTargetSdkVersion
                    // + Android 14+ / 15+ minimum installable targetSdkVersion enforcement:
                    // - Preview codename targetSdkVersion must match an active preview codename.
                    // - Numeric targetSdkVersion (falling back to minSdkVersion only when omitted,
                    //   preserving explicit <= 0 values such as 0 or -1) must meet the Android 14
                    //   (>= 23) / Android 15+ (>= 24) install floor, otherwise Android rejects
                    //   installation with INSTALL_FAILED_DEPRECATED_SDK_VERSION.
                    if (manifestInspection.targetSdkCodename != null) {
                        if (!matchAospPreviewCodename(effectiveActiveCodenames, manifestInspection.targetSdkCodename)) {
                            return "下载文件校验失败：安装包 targetSdkVersion 要求预览版系统代号（${manifestInspection.targetSdkCodename}），与当前设备系统（$activeSummary）不兼容，无法安装"
                        }
                    } else if (manifestInspection.targetSdkVersion != null || manifestInspection.minSdkCodename == null) {
                        val minTargetFloor = minimumInstallableTargetSdk(deviceSdkInt)
                        val effectiveTarget = manifestInspection.effectiveTargetSdkVersion
                        if (minTargetFloor > 1 && effectiveTarget < minTargetFloor) {
                            return "下载文件校验失败：安装包目标系统版本（targetSdkVersion=$effectiveTarget）低于当前设备（API $deviceSdkInt）最低安装要求（API $minTargetFloor），无法安装"
                        }
                    }
                    // Note: Match AOSP ParsingPackageUtils#parseUsesSdk — android:maxSdkVersion is only
                    // enforced for APEX packages, never for normal APKs.

                    // Match AOSP PackageParser (Android 9/10, API 28/29) vs ParsingPackageUtils
                    // (Android 11+, API 30+):
                    // - On API 28/29, PackageParser skips all child subtrees inside <uses-sdk>, so
                    //   <extension-sdk> declarations are NOT enforced.
                    // - On API 30+, enforce <uses-sdk><extension-sdk> parse errors, reject invalid
                    //   extension IDs (< 30) or IDs rejected by SdkExtensions.getExtensionVersion,
                    //   and require actualExtVer >= minExtVer.
                    if (deviceSdkInt >= Build.VERSION_CODES.R) {
                        if (manifestInspection.extensionSdkError != null) {
                            return manifestInspection.extensionSdkError
                        }
                        for ((extSdk, minExtVer) in manifestInspection.requiredExtensionSdks) {
                            if (extSdk < Build.VERSION_CODES.R) {
                                return "下载文件校验失败：安装包声明了无效的 SDK 扩展标识（sdkVersion=$extSdk < 30），无法安装"
                            }
                            val actualExtVer = try {
                                deviceExtensionVersion(extSdk)
                            } catch (_: Throwable) {
                                null
                            }
                            if (actualExtVer == null) {
                                return "下载文件校验失败：当前设备拒绝或不支持安装包要求的 SDK 扩展标识（sdk=$extSdk），无法安装"
                            }
                            if (actualExtVer < minExtVer) {
                                return "下载文件校验失败：安装包要求 SDK 扩展版本（sdk=$extSdk, minExtension=$minExtVer），当前设备扩展版本为 $actualExtVer，无法安装"
                            }
                        }
                    }

                    // Match AOSP ParsingPackageUtils.java (DeferredError.RESOURCES_ARSC_COMPRESSED,
                    // Android 11+ / API 30+): APKs targeting R+ (effectiveTargetSdkVersion >= 30 or
                    // preview codename target) MUST store resources.arsc uncompressed (STORED,
                    // method 0) AND with its Local File Header data start offset aligned on a
                    // 4-byte boundary, otherwise PackageManager rejects installation with
                    // INSTALL_PARSE_FAILED_RESOURCES_ARSC_COMPRESSED.
                    if (arscLayout != null &&
                        deviceSdkInt >= Build.VERSION_CODES.R &&
                        (manifestInspection.targetSdkCodename != null ||
                            manifestInspection.effectiveTargetSdkVersion >= Build.VERSION_CODES.R)
                    ) {
                        if (arscLayout.centralMethod != ZipEntry.STORED ||
                            arscLayout.localMethod != ZipEntry.STORED
                        ) {
                            return "下载文件校验失败：安装包目标系统为 Android 11+（API 30+），但 resources.arsc 被压缩存储，系统安装器将拒绝安装"
                        }
                        if (arscLayout.dataOffset % RESOURCES_ARSC_ALIGNMENT_BYTES != 0L) {
                            return "下载文件校验失败：安装包目标系统为 Android 11+（API 30+），但 resources.arsc 数据偏移（${arscLayout.dataOffset}）未按 4 字节对齐，系统安装器将拒绝安装"
                        }
                    }

                    val packagedAbis = LinkedHashSet<String>()
                    val entries = zip.entries()
                    while (entries.hasMoreElements()) {
                        val entry = entries.nextElement()
                        if (entry.isDirectory) continue
                        extractAospNativeLibraryAbi(
                            entryPath = entry.name,
                            isDebuggable = manifestInspection.isDebuggable
                        )?.let { packagedAbis.add(it) }
                    }
                    if (packagedAbis.isNotEmpty() &&
                        exactDeviceAbis.isNotEmpty() &&
                        packagedAbis.none { it in exactDeviceAbis }
                    ) {
                        val formattedPackagedAbis = packagedAbis.joinToString(", ") { abi ->
                            abi.ifEmpty { "<empty>" }
                        }
                        return "下载文件校验失败：安装包原生库架构（$formattedPackagedAbis）与当前设备（${exactDeviceAbis.joinToString(", ")}）不兼容"
                    }
                    null
                }
            } catch (_: Exception) {
                "下载文件校验失败：APK 压缩包结构损坏，无法安装"
            }
        }

        internal fun toReleaseUpdateInfo(
            release: GithubReleaseDto,
            currentVersion: String,
            fallbackHtmlUrl: String = "",
            supportedAbis: List<String> = deviceSupportedAbis()
        ): ReleaseUpdateInfo {
            val rankedApks = rankCompatibleApkAssets(release.assets, supportedAbis)
            val bestApk = rankedApks.firstOrNull()
            val fallbackCandidates = rankedApks
                .drop(1)
                .mapNotNull { asset ->
                    val name = asset.name.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                    ReleaseApkCandidate(
                        apkAssetName = name,
                        apkSizeBytes = asset.size,
                        browserDownloadUrl = asset.browserDownloadUrl?.takeIf { it.isNotBlank() },
                        apiAssetUrl = asset.url?.takeIf { it.isNotBlank() }
                    )
                }
            val normalizedLatest = VersionComparator.normalizeVersion(release.tagName)
                .ifBlank { release.tagName }
            val hasUpdate = VersionComparator.isUpdateAvailable(currentVersion, release.tagName)

            return ReleaseUpdateInfo(
                currentVersionName = currentVersion,
                latestTagName = release.tagName,
                latestVersionName = normalizedLatest,
                hasUpdate = hasUpdate,
                releaseTitle = release.name?.takeIf { it.isNotBlank() } ?: release.tagName,
                releaseNotes = release.body.orEmpty(),
                publishedAt = release.publishedAt.orEmpty(),
                apkAssetName = bestApk?.name?.takeIf { it.isNotBlank() },
                apkSizeBytes = bestApk?.size ?: 0L,
                browserDownloadUrl = bestApk?.browserDownloadUrl?.takeIf { it.isNotBlank() },
                apiAssetUrl = bestApk?.url?.takeIf { it.isNotBlank() },
                htmlReleaseUrl = release.htmlUrl?.takeIf { it.isNotBlank() } ?: fallbackHtmlUrl,
                fallbackApkCandidates = fallbackCandidates
            )
        }

        fun hasValidApkMagicBytes(bytes: ByteArray): Boolean {
            if (bytes.size < APK_ZIP_MAGIC.size) return false
            for (i in APK_ZIP_MAGIC.indices) {
                if (bytes[i] != APK_ZIP_MAGIC[i]) return false
            }
            return true
        }

        fun isValidApkFile(file: File): Boolean {
            if (!file.exists() || !file.isFile || file.length() < APK_ZIP_MAGIC.size) {
                return false
            }
            return runCatching {
                val header = ByteArray(APK_ZIP_MAGIC.size)
                FileInputStream(file).use { input ->
                    var offset = 0
                    while (offset < header.size) {
                        val read = input.read(header, offset, header.size - offset)
                        if (read <= 0) return@runCatching false
                        offset += read
                    }
                }
                hasValidApkMagicBytes(header)
            }.getOrDefault(false)
        }

        internal fun purgeStaleUpdateFiles(updatesDir: File) {
            val children = updatesDir.listFiles() ?: return
            for (child in children) {
                if (!child.isFile) continue
                val lowerName = child.name.lowercase(Locale.ROOT)
                if (lowerName.endsWith(".part") ||
                    (lowerName.startsWith("purestream-") && lowerName.endsWith(".apk"))
                ) {
                    try {
                        child.delete()
                    } catch (_: SecurityException) {
                        // Ignore best-effort stale cache cleanup errors.
                    }
                }
            }
        }

        private fun sanitizeApkFileName(rawName: String?): String {
            val base = rawName
                ?.trim()
                ?.substringAfterLast('/')
                ?.substringAfterLast('\\')
                ?.takeIf { it.isNotBlank() && it != "." && it != ".." }
                ?: DEFAULT_APK_FILE_NAME
            return if (base.endsWith(".apk", ignoreCase = true)) base else "$base.apk"
        }

        internal fun buildNotFoundOrPrivateHint(
            owner: String,
            repo: String,
            hasToken: Boolean
        ): String {
            return if (!hasToken) {
                "未找到更新源（HTTP 404）：若 GitHub 仓库 $owner/$repo 为私有仓库（Private），请在「更新设置」中配置具有只读权限（Contents: Read-only）的 GitHub Token，或将该仓库设为公开（Public）。"
            } else {
                "未找到仓库或访问受限（HTTP 404）：请确认 $owner/$repo 仓库名称无误，且配置的只读 GitHub Token 已授权访问该私有仓库的 Contents。"
            }
        }

        private fun mapHttpErrorState(
            code: Int,
            rateLimitRemaining: String?,
            owner: String,
            repo: String,
            hasToken: Boolean
        ): UpdateDownloadState.Error {
            return when (code) {
                401 -> UpdateDownloadState.Error(
                    message = "GitHub Token 无效或已过期（HTTP 401）：请在「更新设置」中更新只读 GitHub Token。",
                    isPrivateOrNotFound = true
                )
                403 -> {
                    if (rateLimitRemaining == "0") {
                        UpdateDownloadState.Error(
                            message = "GitHub API 匿名请求配额已耗尽（HTTP 403）：可在「更新设置」中配置 GitHub Token 提高配额，或稍后再试。",
                            isPrivateOrNotFound = false
                        )
                    } else {
                        UpdateDownloadState.Error(
                            message = "无权访问仓库 $owner/$repo（HTTP 403）：若为私有仓库，请确认 GitHub Token 拥有 Contents: Read-only 权限。",
                            isPrivateOrNotFound = true
                        )
                    }
                }
                404 -> UpdateDownloadState.Error(
                    message = buildNotFoundOrPrivateHint(owner, repo, hasToken),
                    isPrivateOrNotFound = true
                )
                else -> UpdateDownloadState.Error(
                    message = "获取 GitHub Release 失败（HTTP $code）",
                    isPrivateOrNotFound = false
                )
            }
        }
    }
}
