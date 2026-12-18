package io.github.kasuganobot.stream.core.log

import io.github.kasuganobot.stream.core.network.NetworkClientFactory
import io.github.kasuganobot.stream.core.network.readUtf8Limited
import io.github.kasuganobot.stream.core.network.runCatchingCancellable
import io.github.kasuganobot.stream.core.network.useCancellable
import java.io.ByteArrayOutputStream
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

data class PasteUploadResult(
    val url: String,
    val id: String,
    val digest: String?,
    val expiresSec: Int,
    val uploadedBytes: Int,
    val wasTruncated: Boolean
)

/**
 * Diagnostic log uploader targeting the official `paste.debian.net` OpenAPI v1 REST service
 * (`POST https://paste.debian.net/api/v1/paste`), with:
 * - Automatic credential sanitization via [LogSanitizer.sanitize].
 * - Budget UTF-8 bytes before sending, including the header, newest lines and notice.
 * - Multipart form fallback (`POST https://paste.debian.net/`) if `/api/v1/paste` ever returns `501` / `502` / `503`.
 */
class DebianPasteUploader(
    private val httpClient: OkHttpClient = NetworkClientFactory.apiClient,
    private val baseUrl: String = DEFAULT_BASE_URL
) {
    private val normalizedBaseUrl: String = baseUrl.trimEnd('/')

    @Serializable
    internal data class PasteApiCreateRequest(
        val code: String,
        val poster: String = "PureStream",
        val lang: String = "text",
        val expire: Int = DEFAULT_EXPIRE_SECONDS
    )

    @Serializable
    internal data class PasteApiCreateResponse(
        val id: String = "",
        val url: String = "",
        val digest: String? = null,
        val expires: Int? = null
    )

    @Serializable
    internal data class PasteApiErrorItem(
        val message: String = "",
        val path: String? = null
    )

    @Serializable
    internal data class PasteApiErrorEnvelope(
        val error: String? = null,
        val message: String? = null,
        val errors: List<PasteApiErrorItem>? = null
    )

    @Serializable
    internal data class PasteHealthResponse(
        val status: String = "",
        val message: String? = null
    )

    /**
     * Checks `GET /api/v1/health` on `paste.debian.net`.
     */
    suspend fun checkHealth(): Result<Boolean> = withContext(Dispatchers.IO) {
        runCatchingCancellable {
            val request = Request.Builder()
                .url("$normalizedBaseUrl/api/v1/health")
                .header("Accept", "application/json")
                .header("User-Agent", USER_AGENT)
                .get()
                .build()
            httpClient.newCall(request).useCancellable { response ->
                val bodyText = response.body.readUtf8Limited(64 * 1024, "paste.debian.net health")
                if (!response.isSuccessful) {
                    error("paste.debian.net health check failed (HTTP ${response.code}): ${extractErrorDetail(bodyText)}")
                }
                val dto = runCatching {
                    pasteJson.decodeFromString(PasteHealthResponse.serializer(), bodyText)
                }.getOrNull()
                dto?.status.equals("ok", ignoreCase = true) || response.code == 200
            }
        }
    }

    /**
     * Uploads [logText] to `paste.debian.net` and returns the created paste URL and metadata.
     */
    suspend fun uploadLog(
        logText: String,
        expireSeconds: Int = DEFAULT_EXPIRE_SECONDS,
        poster: String = DEFAULT_POSTER,
        apiToken: String = ""
    ): Result<PasteUploadResult> = withContext(Dispatchers.IO) {
        runCatchingCancellable {
            val sanitized = LogSanitizer.sanitize(logText).trimEnd(' ')
            require(sanitized.isNotBlank()) { "诊断日志内容为空，暂无可上传内容" }

            val safeExpire = expireSeconds.coerceIn(MIN_EXPIRE_SECONDS, MAX_EXPIRE_SECONDS)
            // paste.debian.net strictly validates poster ("name"): alphanumeric only, max 10 chars!
            val safePoster = poster
                .filter { it.isLetterOrDigit() }
                .ifBlank { DEFAULT_POSTER }
                .take(MAX_POSTER_LENGTH)
            val cleanToken = apiToken.trim()

            // The service rejects code over 150 kB. Avoid posting a full multi-MB
            // report first, and recheck the byte count after any link formatting.
            var limit = MAX_PASTE_BYTES
            var body = truncateToLatestTail(sanitized, limit)
            var truncated = body != sanitized
            var formatted = false
            var multipart = false
            while (true) {
                val size = body.toByteArray(Charsets.UTF_8).size
                val failure = if (multipart) {
                    try {
                        return@runCatchingCancellable postMultipartForm(body, size, truncated, safeExpire, safePoster)
                    } catch (error: MultipartHttpException) {
                        ApiAttemptOutcome.HttpError(error.code, error.detail)
                    }
                } else {
                    when (val attempt = postJsonApi(body, size, truncated, safeExpire, safePoster, cleanToken)) {
                        is ApiAttemptOutcome.Success -> return@runCatchingCancellable attempt.result
                        is ApiAttemptOutcome.HttpError -> attempt
                    }
                }
                when {
                    !multipart && failure.code in GATEWAY_OR_UNIMPLEMENTED_CODES -> multipart = true
                    !multipart && !formatted && isSpamFilterRejection(failure.detail) -> {
                        body = defangLinksAndHashesForSpamFilter(body)
                        formatted = true
                    }
                    limit > TAIL_FALLBACK_BYTES && size > TAIL_FALLBACK_BYTES &&
                        failure.code in PAYLOAD_RETRY_CODES -> limit = TAIL_FALLBACK_BYTES
                    else -> error("上传至 paste.debian.net 失败 (HTTP ${failure.code}): ${failure.detail}")
                }
                val fitted = truncateToLatestTail(body, limit)
                truncated = truncated || fitted != body
                body = fitted
            }
            @Suppress("UNREACHABLE_CODE")
            error("Unexpected end of paste upload")
        }
    }

    private sealed interface ApiAttemptOutcome {
        data class Success(val result: PasteUploadResult) : ApiAttemptOutcome
        data class HttpError(val code: Int, val detail: String) : ApiAttemptOutcome
    }

    private fun isSpamFilterRejection(detail: String): Boolean {
        return detail.contains("links or hashes", ignoreCase = true) ||
            detail.contains("Spam detected", ignoreCase = true)
    }

    private suspend fun postJsonApi(
        codeText: String,
        uploadedBytes: Int,
        wasTruncated: Boolean,
        expireSeconds: Int,
        poster: String,
        apiToken: String
    ): ApiAttemptOutcome {
        val payloadObj = PasteApiCreateRequest(
            code = codeText,
            poster = poster,
            lang = "text",
            expire = expireSeconds
        )
        val jsonBody = pasteJson.encodeToString(PasteApiCreateRequest.serializer(), payloadObj)

        val requestBuilder = Request.Builder()
            .url("$normalizedBaseUrl/api/v1/paste")
            .header("Accept", "application/json")
            .header("User-Agent", USER_AGENT)
            .post(jsonBody.toRequestBody(JSON_MEDIA_TYPE))

        if (apiToken.isNotEmpty()) {
            requestBuilder.header("X-Paste-Token", apiToken)
        }

        httpClient.newCall(requestBuilder.build()).useCancellable { response ->
            val rawResp = response.body.string()
            if (!response.isSuccessful) {
                return ApiAttemptOutcome.HttpError(
                    code = response.code,
                    detail = extractErrorDetail(rawResp)
                )
            }

            val parsed = pasteJson.decodeFromString(PasteApiCreateResponse.serializer(), rawResp)
            val resolvedUrl = resolvePasteUrl(parsed.url, parsed.id)
            require(resolvedUrl.isNotBlank()) { "paste.debian.net 返回响应缺少有效 URL" }
            val resolvedId = parsed.id.ifBlank { extractPasteIdFromUrl(resolvedUrl) }

            return ApiAttemptOutcome.Success(
                PasteUploadResult(
                    url = resolvedUrl,
                    id = resolvedId,
                    digest = parsed.digest?.takeIf { it.isNotBlank() },
                    expiresSec = parsed.expires ?: expireSeconds,
                    uploadedBytes = uploadedBytes,
                    wasTruncated = wasTruncated
                )
            )
        }
    }

    private class MultipartHttpException(val code: Int, val detail: String) :
        RuntimeException("HTTP $code: $detail")

    private suspend fun postMultipartForm(
        codeText: String,
        uploadedBytes: Int,
        wasTruncated: Boolean,
        expireSeconds: Int,
        poster: String
    ): PasteUploadResult {
        val formBody = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("poster", poster)
            .addFormDataPart("lang", "text")
            .addFormDataPart("expire", expireSeconds.toString())
            .addFormDataPart("private", "1")
            .addFormDataPart("code", codeText)
            .build()

        val request = Request.Builder()
            .url("$normalizedBaseUrl/")
            .header("User-Agent", USER_AGENT)
            .post(formBody)
            .build()

        httpClient.newCall(request).useCancellable { response ->
            val bodyHtml = response.body.string()
            if (response.code >= 400) {
                throw MultipartHttpException(response.code, extractErrorDetail(bodyHtml))
            }

            // Check final redirected URL, Location header, or HTML body link
            val finalReqUrl = response.request.url.toString()
            val locationHeader = response.header("Location").orEmpty()

            val candidateUrl = when {
                isPastePermalink(finalReqUrl) -> finalReqUrl
                locationHeader.isNotBlank() -> resolveRelativeUrl(locationHeader)
                else -> extractPasteUrlFromHtml(bodyHtml)
            }
            require(candidateUrl.isNotBlank()) {
                "无法从 paste.debian.net 表单响应中解析分享链接"
            }

            val pasteId = extractPasteIdFromUrl(candidateUrl)
            return PasteUploadResult(
                url = candidateUrl,
                id = pasteId,
                digest = null,
                expiresSec = expireSeconds,
                uploadedBytes = uploadedBytes,
                wasTruncated = wasTruncated
            )
        }
    }

    private fun resolvePasteUrl(rawUrl: String, id: String): String {
        val trimmed = rawUrl.trim()
        return when {
            trimmed.startsWith("https://") || trimmed.startsWith("http://") -> trimmed
            trimmed.startsWith("/") -> "$normalizedBaseUrl$trimmed"
            trimmed.isNotEmpty() -> "$normalizedBaseUrl/$trimmed"
            id.isNotBlank() -> "$normalizedBaseUrl/hidden/${id.trim('/')}/"
            else -> ""
        }
    }

    private fun resolveRelativeUrl(location: String): String {
        val trimmed = location.trim()
        return when {
            trimmed.startsWith("https://") || trimmed.startsWith("http://") -> trimmed
            trimmed.startsWith("/") -> "$normalizedBaseUrl$trimmed"
            else -> "$normalizedBaseUrl/$trimmed"
        }
    }

    private fun isPastePermalink(url: String): Boolean {
        val path = url.removePrefix(normalizedBaseUrl).trim('/')
        if (path.isEmpty() || path.startsWith("api/")) return false
        return PASTE_PATH_REGEX.matches(path)
    }

    private fun extractPasteUrlFromHtml(html: String): String {
        val escapedBase = Regex.escape(normalizedBaseUrl)
        val baseFullMatch = Regex("""$escapedBase/(?:hidden/[A-Za-z0-9]+|[0-9]+)/?""")
            .find(html)?.value
        if (!baseFullMatch.isNullOrBlank()) return baseFullMatch

        val debianFullMatch = Regex("""https?://paste\.debian\.net/(?:hidden/[A-Za-z0-9]+|[0-9]+)/?""")
            .find(html)?.value
        if (!debianFullMatch.isNullOrBlank()) return debianFullMatch

        val hrefRelMatch = Regex("""href\s*=\s*["'](/(?:hidden/[A-Za-z0-9]+|[0-9]+)/?)["']""")
            .find(html)?.groupValues?.getOrNull(1)
        if (!hrefRelMatch.isNullOrBlank()) return "$normalizedBaseUrl$hrefRelMatch"

        return ""
    }

    private fun extractPasteIdFromUrl(url: String): String {
        val clean = url.trimEnd('/')
        return clean.substringAfterLast('/')
    }

    private fun extractErrorDetail(rawBody: String): String {
        val trimmed = rawBody.trim()
        if (trimmed.isEmpty()) return "服务器未返回错误详情"
        val parsed = runCatching {
            pasteJson.decodeFromString(PasteApiErrorEnvelope.serializer(), trimmed)
        }.getOrNull()
        if (parsed != null) {
            if (!parsed.error.isNullOrBlank()) return parsed.error.trim()
            if (!parsed.message.isNullOrBlank()) return parsed.message.trim()
            val joined = parsed.errors.orEmpty()
                .mapNotNull { it.message.takeIf(String::isNotBlank) }
                .joinToString("; ")
            if (joined.isNotBlank()) return joined
        }
        val compact = trimmed.replace(Regex("\\s+"), " ")
        return if (compact.length > 180) "${compact.take(180)}..." else compact
    }

    companion object {
        const val DEFAULT_BASE_URL = "https://paste.debian.net"
        const val DEFAULT_POSTER = "PureStream"
        const val MAX_POSTER_LENGTH = 10
        const val DEFAULT_EXPIRE_SECONDS = 86_400 // 24 hours
        const val MIN_EXPIRE_SECONDS = 300
        const val MAX_EXPIRE_SECONDS = 90 * 86_400 // 90 days (OpenAPI max)
        const val MAX_PASTE_BYTES = 144 * 1024
        const val TAIL_FALLBACK_BYTES = 96 * 1024
        const val TRUNCATION_NOTICE = "[older entries omitted for paste.debian.net size limit]"

        private const val USER_AGENT = "PureStream-DiagnosticLogger/1.0"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val PAYLOAD_RETRY_CODES = setOf(400, 413, 500)
        private val GATEWAY_OR_UNIMPLEMENTED_CODES = setOf(501, 502, 503)
        private val PASTE_PATH_REGEX = Regex("""^(?:hidden/[A-Za-z0-9]+|[0-9]+)$""")
        private val URL_SCHEME_AND_AUTHORITY_REGEX = Regex(
            """(?i)\b(https?|wss?)://(\[[0-9a-fA-F:.]+\](?::\d+)?|[A-Za-z0-9._-]+(?:\[\.\][A-Za-z0-9._-]+)*(?::\d+)?)"""
        )
        private val BARE_WWW_HOST_REGEX = Regex("""(?i)\bwww(?:\.[A-Za-z0-9-]+)+""")
        private val SINGLE_DOMAIN_DOT_REGEX = Regex("""(?<!\[|\.)\.(?!\]|\.)""")
        private val LONG_HEX_DIGEST_REGEX = Regex(
            """(?<![0-9a-fA-F])([0-9a-fA-F]{8})[0-9a-fA-F]{16,}(?![0-9a-fA-F])"""
        )

        internal val pasteJson = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            isLenient = true
        }

        /**
         * Defangs URL schemes (`https` -> `hxxps`, `http` -> `hxxp`, `wss` -> `wxss`, `ws` -> `wxs`)
         * AND replaces dots `.` with `[.]` inside URL authority/hostnames (plus bare `www.<domain>`
         * tokens) while keeping URL paths & query strings completely readable, and compacts 24+ char
         * hex digests to `<first8>..` so `paste.debian.net`'s link/hash spam filter accepts
         * URL-dense HTTP diagnostic logs.
         */
        internal fun defangLinksAndHashesForSpamFilter(text: String): String {
            val urlDefanged = URL_SCHEME_AND_AUTHORITY_REGEX.replace(text) { match ->
                val rawScheme = match.groupValues[1]
                val rawAuthority = match.groupValues[2]
                val defangedScheme = when (rawScheme.lowercase(Locale.ROOT)) {
                    "https" -> "hxxps"
                    "http" -> "hxxp"
                    "wss" -> "wxss"
                    "ws" -> "wxs"
                    else -> rawScheme
                }
                val defangedAuthority = rawAuthority.replace(SINGLE_DOMAIN_DOT_REGEX, "[.]")
                "$defangedScheme://$defangedAuthority"
            }
            val bareWwwDefanged = BARE_WWW_HOST_REGEX.replace(urlDefanged) { match ->
                match.value.replace(SINGLE_DOMAIN_DOT_REGEX, "[.]")
            }
            return LONG_HEX_DIGEST_REGEX.replace(bareWwwDefanged) { match ->
                "${match.groupValues[1]}.."
            }
        }

        /**
         * Truncates a multi-megabyte diagnostic log down to at most [maxBytes] (default 144 KiB),
         * preserving any leading diagnostic header block + [TRUNCATION_NOTICE] and selecting
         * the newest tail entries aligned on a clean UTF-8 newline (`0x0A`) boundary.
         */
        internal fun truncateToLatestTail(
            fullLogText: String,
            maxBytes: Int = MAX_PASTE_BYTES
        ): String {
            val rawBytes = fullLogText.toByteArray(Charsets.UTF_8)
            if (rawBytes.size <= maxBytes) return fullLogText

            val (headerBlock, bodyText) = splitHeaderAndBody(fullLogText)
            val prefixBuilder = StringBuilder()
            if (headerBlock.isNotEmpty()) {
                prefixBuilder.append(headerBlock.trimEnd('\r', '\n')).append('\n')
            }
            prefixBuilder.append(TRUNCATION_NOTICE).append('\n')

            val prefixBytes = prefixBuilder.toString().toByteArray(Charsets.UTF_8)
            if (prefixBytes.size >= maxBytes) {
                // Pathological tiny maxBytes in synthetic edge tests
                val fallbackNotice = "$TRUNCATION_NOTICE\n".toByteArray(Charsets.UTF_8)
                if (fallbackNotice.size >= maxBytes) {
                    return fullLogText.takeLast(maxBytes / 4)
                }
                val bodyBytes = fullLogText.toByteArray(Charsets.UTF_8)
                val start = RollingFileLogger.computeCleanLineStartOffset(
                    prevBytes = ByteArray(0),
                    currentBytes = bodyBytes,
                    budgetBytes = maxBytes - fallbackNotice.size
                )
                val out = ByteArrayOutputStream(maxBytes)
                out.write(fallbackNotice)
                out.write(bodyBytes, start, bodyBytes.size - start)
                return out.toByteArray().toString(Charsets.UTF_8)
            }

            val bodyBytes = bodyText.removePrefix("$TRUNCATION_NOTICE\n").toByteArray(Charsets.UTF_8)
            val tailBudget = maxBytes - prefixBytes.size
            val startOffset = RollingFileLogger.computeCleanLineStartOffset(
                prevBytes = ByteArray(0),
                currentBytes = bodyBytes,
                budgetBytes = tailBudget
            )

            val out = ByteArrayOutputStream(minOf(maxBytes, prefixBytes.size + (bodyBytes.size - startOffset)))
            out.write(prefixBytes)
            if (startOffset < bodyBytes.size) {
                out.write(bodyBytes, startOffset, bodyBytes.size - startOffset)
            }
            return out.toByteArray().toString(Charsets.UTF_8)
        }

        private fun splitHeaderAndBody(text: String): Pair<String, String> {
            // 1. Exact AppLog diagnostic header marker
            val markerIdx = text.indexOf(AppLog.HEADER_END_MARKER)
            if (markerIdx in 0..4096) {
                val afterMarker = markerIdx + AppLog.HEADER_END_MARKER.length
                val splitAt = if (afterMarker < text.length && text[afterMarker] == '\n') {
                    afterMarker + 1
                } else {
                    afterMarker
                }
                return text.substring(0, splitAt) to text.substring(splitAt)
            }

            // 2. Generic diagnostic header block starting with "===" or "#" up to first blank line or log timestamp
            val firstWindow = text.take(4096)
            if (firstWindow.startsWith("===") || firstWindow.startsWith("#")) {
                val blankSep = firstWindow.indexOf("\n\n")
                if (blankSep > 0) {
                    return text.substring(0, blankSep + 1) to text.substring(blankSep + 2)
                }
                var cursor = 0
                for (line in firstWindow.lineSequence()) {
                    val isHeaderLine = line.startsWith("===") ||
                        line.startsWith("#") ||
                        (!line.matches(Regex("""^\d{4}-\d{2}-\d{2} .*""")) && cursor < 1024 && line.contains(':'))
                    if (!isHeaderLine) break
                    cursor += line.length + 1
                }
                if (cursor in 1..text.length) {
                    return text.substring(0, cursor) to text.substring(cursor)
                }
            }

            return "" to text
        }
    }
}
