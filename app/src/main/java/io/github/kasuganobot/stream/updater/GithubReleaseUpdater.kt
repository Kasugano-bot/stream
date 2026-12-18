package io.github.kasuganobot.stream.updater

import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import io.github.kasuganobot.stream.BuildConfig
import io.github.kasuganobot.stream.core.model.ReleaseUpdateInfo
import io.github.kasuganobot.stream.core.network.NetworkClientFactory
import io.github.kasuganobot.stream.core.network.readUtf8Limited
import io.github.kasuganobot.stream.core.network.useCancellable
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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
    private val monotonicClockMs: () -> Long = { System.nanoTime() / 1_000_000L }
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
        monotonicClockMs = monotonicClockMs
    )

    private data class CheckCacheKey(
        val owner: String,
        val repo: String,
        val githubToken: String,
        val currentVersionName: String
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
    ): Result<ReleaseUpdateInfo> {
        val cleanOwner = owner.trim()
        val cleanRepo = repo.trim()
        val cleanToken = githubToken.trim()

        if (cleanOwner.isEmpty() || cleanRepo.isEmpty()) {
            val msg = "GitHub 仓库 Owner 或 Repo 不能为空"
            _state.value = UpdateDownloadState.Error(msg, isPrivateOrNotFound = false)
            return Result.failure(IllegalArgumentException(msg))
        }

        val cacheKey = CheckCacheKey(
            owner = cleanOwner,
            repo = cleanRepo,
            githubToken = cleanToken,
            currentVersionName = currentVersionName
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

                val selectedRelease: GithubReleaseDto? = when (latestResponse.code) {
                    200 -> parseSingleRelease(latestResponse.body).takeUnless { it.draft }
                    404 -> {
                        // Fallback to /releases?per_page=5 in case only pre-releases exist
                        val listUrl = "$base/repos/$cleanOwner/$cleanRepo/releases?per_page=5"
                        val listResponse = executeApiGet(listUrl, cleanToken)
                        when (listResponse.code) {
                            200 -> selectNewestRelease(parseReleaseList(listResponse.body))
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
                    fallbackHtmlUrl = "https://github.com/$cleanOwner/$cleanRepo/releases"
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

    /**
     * Downloads the release APK into `cacheDir/updates/<apkAssetName>` and validates its ZIP/APK magic header.
     *
     * Private + Public Repo Compatibility:
     * - When `githubToken.isNotBlank()` and `info.apiAssetUrl != null`: requests `info.apiAssetUrl`
     *   with `Authorization: Bearer <token>` and `Accept: application/octet-stream` (OkHttp automatically
     *   follows GitHub's 302 redirect to `objects.githubusercontent.com` while stripping `Authorization`
     *   across hosts!).
     * - When `githubToken.isBlank()`: downloads directly from `info.browserDownloadUrl`.
     */
    suspend fun downloadUpdate(
        info: ReleaseUpdateInfo,
        githubToken: String = ""
    ): Result<File> {
        val cleanToken = githubToken.trim()
        val apiAssetUrl = info.apiAssetUrl?.takeIf { it.isNotBlank() }
        val useAuthenticatedApiAsset = cleanToken.isNotEmpty() && apiAssetUrl != null
        val downloadUrl = if (apiAssetUrl != null && cleanToken.isNotEmpty()) {
            apiAssetUrl
        } else {
            info.browserDownloadUrl?.takeIf { it.isNotBlank() }
                ?: apiAssetUrl
        }

        if (downloadUrl.isNullOrBlank()) {
            val msg = "当前 Release 未提供可下载的 APK 安装包资产"
            _state.value = UpdateDownloadState.Error(msg, isPrivateOrNotFound = false)
            return Result.failure(IllegalStateException(msg))
        }

        val safeAssetName = sanitizeApkFileName(info.apkAssetName)
        val updatesDir = File(context.cacheDir, UPDATES_CACHE_SUBDIR)
        val targetFile = File(updatesDir, safeAssetName)
        val tempFile = File(updatesDir, "$safeAssetName.part")

        return withContext(Dispatchers.IO) {
            try {
                if (!updatesDir.exists() && !updatesDir.mkdirs() && !updatesDir.exists()) {
                    throw IOException("无法创建更新缓存目录: ${updatesDir.absolutePath}")
                }
                purgeStaleUpdateFiles(updatesDir)

                val initialTotal = info.apkSizeBytes.coerceAtLeast(0L)
                _state.value = UpdateDownloadState.Downloading(
                    info = info,
                    bytesRead = 0L,
                    totalBytes = initialTotal,
                    progress = 0f
                )

                val requestBuilder = Request.Builder()
                    .url(downloadUrl)
                    .get()
                    .header("User-Agent", "PureStream-Android/$currentVersionName")
                    .header("Accept", "application/octet-stream")

                if (useAuthenticatedApiAsset) {
                    requestBuilder
                        .header("Authorization", "Bearer $cleanToken")
                        .header("X-GitHub-Api-Version", GITHUB_API_VERSION)
                }

                val downloadClient = httpClient.newBuilder()
                    .readTimeout(60, TimeUnit.SECONDS)
                    .followRedirects(true)
                    .followSslRedirects(true)
                    .build()

                downloadClient.newCall(requestBuilder.build()).useCancellable { response ->
                    if (!response.isSuccessful) {
                        val isAuthOrNotFound = response.code == 401 || response.code == 403 || response.code == 404
                        val msg = if (isAuthOrNotFound && cleanToken.isEmpty()) {
                            "APK 下载失败（HTTP ${response.code}）：若仓库为私有（Private），请在更新设置中配置只读 GitHub Token。"
                        } else {
                            "APK 下载失败（HTTP ${response.code} ${response.message}）"
                        }
                        _state.value = UpdateDownloadState.Error(
                            message = msg,
                            isPrivateOrNotFound = isAuthOrNotFound
                        )
                        return@withContext Result.failure(IOException(msg))
                    }

                    val body = response.body
                    val contentLength = body.contentLength()
                    val totalBytes = when {
                        contentLength > 0L -> contentLength
                        info.apkSizeBytes > 0L -> info.apkSizeBytes
                        else -> -1L
                    }

                    var bytesRead = 0L
                    var lastEmittedBytes = 0L
                    var lastEmitTimeMs = monotonicClockMs() - PROGRESS_INTERVAL_MS

                    body.byteStream().use { input ->
                        FileOutputStream(tempFile).use { output ->
                            val buffer = ByteArray(DOWNLOAD_BUFFER_BYTES)
                            while (true) {
                                coroutineContext.ensureActive()
                                val read = input.read(buffer)
                                if (read < 0) break
                                if (read == 0) continue

                                output.write(buffer, 0, read)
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
                                        info = info,
                                        bytesRead = bytesRead,
                                        totalBytes = totalBytes.coerceAtLeast(bytesRead),
                                        progress = progress
                                    )
                                }
                            }
                            output.flush()
                        }
                    }

                    coroutineContext.ensureActive()
                    if (contentLength > 0L && bytesRead < contentLength) {
                        tempFile.delete()
                        val msg = "APK 下载不完整：仅接收 $bytesRead / $contentLength 字节"
                        _state.value = UpdateDownloadState.Error(msg, isPrivateOrNotFound = false)
                        return@withContext Result.failure(IOException(msg))
                    }

                    if (!isValidApkFile(tempFile)) {
                        tempFile.delete()
                        val msg = "下载文件校验失败：文件为空或不是有效的 APK 安装包（ZIP Magic 校验未通过）"
                        _state.value = UpdateDownloadState.Error(msg, isPrivateOrNotFound = false)
                        return@withContext Result.failure(IOException(msg))
                    }

                    if (targetFile.exists() && !targetFile.delete()) {
                        throw IOException("无法覆盖旧安装包缓存文件: ${targetFile.name}")
                    }
                    if (!tempFile.renameTo(targetFile)) {
                        tempFile.copyTo(targetFile, overwrite = true)
                        tempFile.delete()
                    }

                    val finalBytes = targetFile.length()
                    _state.value = UpdateDownloadState.Downloading(
                        info = info,
                        bytesRead = finalBytes,
                        totalBytes = finalBytes,
                        progress = 1f
                    )
                    _state.value = UpdateDownloadState.ReadyToInstall(
                        info = info,
                        apkFile = targetFile
                    )
                    Result.success(targetFile)
                }
            } catch (ce: CancellationException) {
                tempFile.delete()
                _state.value = UpdateDownloadState.Idle
                throw ce
            } catch (e: Exception) {
                tempFile.delete()
                val msg = "下载更新失败：${e.message ?: e.javaClass.simpleName}"
                _state.value = UpdateDownloadState.Error(msg, isPrivateOrNotFound = false)
                Result.failure(e)
            }
        }
    }

    /**
     * Builds the system APK installation `Intent` (or redirects to Unknown App Sources settings
     * if `canRequestPackageInstalls()` has not been granted yet).
     */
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

        internal fun selectNewestRelease(releases: List<GithubReleaseDto>): GithubReleaseDto? {
            val published = releases.filter { !it.draft && it.tagName.isNotBlank() }
            if (published.isEmpty()) return null
            return published.maxWithOrNull { a, b ->
                VersionComparator.compareVersions(a.tagName, b.tagName)
            } ?: published.first()
        }

        internal fun selectBestApkAsset(assets: List<GithubAssetDto>): GithubAssetDto? {
            val apkAssets = assets.filter { it.name.endsWith(".apk", ignoreCase = true) }
            if (apkAssets.isEmpty()) return null
            return apkAssets.maxByOrNull { scoreApkAsset(it.name) }
        }

        internal fun scoreApkAsset(fileName: String): Int {
            val lower = fileName.lowercase(Locale.ROOT)
            val abiScore = when {
                "arm64-v8a" in lower -> 100
                "arm64" in lower || "aarch64" in lower -> 95
                "universal" in lower -> 90
                "armeabi-v7a" !in lower &&
                    "armeabi" !in lower &&
                    "x86_64" !in lower &&
                    "x86" !in lower -> 85
                "x86_64" in lower -> 50
                "armeabi-v7a" in lower || "armeabi" in lower -> 40
                "x86" in lower -> 30
                else -> 60
            }
            val buildVariantBonus = when {
                "release" in lower -> 3
                "signed" in lower -> 2
                "debug" in lower -> -2
                else -> 0
            }
            return abiScore + buildVariantBonus
        }

        internal fun toReleaseUpdateInfo(
            release: GithubReleaseDto,
            currentVersion: String,
            fallbackHtmlUrl: String = ""
        ): ReleaseUpdateInfo {
            val bestApk = selectBestApkAsset(release.assets)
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
                htmlReleaseUrl = release.htmlUrl?.takeIf { it.isNotBlank() } ?: fallbackHtmlUrl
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
                    runCatching { child.delete() }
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
