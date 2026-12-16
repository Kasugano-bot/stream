package io.github.kasuganobot.stream.core.log

/**
 * Scrubs authentication tokens, session cookies, API keys, and sensitive query parameters
 * from log messages, headers, JSON payloads, and URLs before they touch memory buffers,
 * rolling log files, or exported/uploaded diagnostic reports.
 */
object LogSanitizer {

    // Header: Authorization: Bearer <token> / Basic <token> / token <token>
    private val authorizationHeaderRegex = Regex(
        pattern = """(?i)\b(Authorization\s*:\s*)(Bearer|Basic|Token)\s+([^\s,;'"\]}\r\n]+)""",
    )

    // Standalone Bearer tokens (e.g. logged header value without header name)
    private val standaloneBearerRegex = Regex(
        pattern = """\b(Bearer)\s+([A-Za-z0-9._~+/=-]{8,})"""
    )

    // Raw GitHub Personal Access Tokens anywhere in free text
    private val rawGithubPatRegex = Regex(
        pattern = """\b(?:ghp|gho|ghu|ghs|ghr)_[A-Za-z0-9_]{12,}\b|\bgithub_pat_[A-Za-z0-9_]{12,}\b"""
    )

    // Explicit header format: X-Paste-Token: <secret>, x-tt-passport-csrf-token: <secret>
    private val secretHeaderColonRegex = Regex(
        pattern = """(?i)\b(X-Paste-Token|X-Api-Token|Api-Key|x-tt-passport-csrf-token|x-tt-passport-aid-sign|x-tt-session-dtrait)\s*:\s*([^\s,;'"\]}\r\n]+)"""
    )

    // Keep the same policy for URLs, cookies, error snippets and old reports. An alias
    // (e.g. volcSecret alongside sign) can otherwise disclose the entire signed URL.
    private const val PRIVATE_KEYS =
        """SESSDATA|bili_jct|DedeUserID__ckMd5|bili_ticket|ac_time_value|csrf|refresh_csrf|correspondPath|qrcode_key|acf_auth|acf_jwt_token|acf_stk|wan_auth37wan|LTP0|dy_auth|PHPSESSID|udb_biztoken|udb_cred|udb_l|udb_c|udb_oar|udb_passdata|udb_passport|sessionid|sessionid_ss|sessionid_sso|sid_tt|sid_guard|sid_ucp_v1|ssid_ucp_v1|sid_ucp_sso_v1|ssid_ucp_sso_v1|passport_csrf_token|passport_csrf_token_default|passport_auth_mix_state|d_ticket|odin_tt|__ac_signature|passToken|serviceToken|ssecurity|kuaishou\.[A-Za-z0-9_.]*_(?:st|ph)|kuaishou\.[A-Za-z0-9_.]*\.at|authToken|qrToken|qrLoginToken|qrLoginSignature|X-Paste-Token|githubToken|github_token|access_token|refresh_token|access_key|apiToken|api_token|""" +
        """buvid[34]|buvid_fp|DedeUserID|acf_uid|ttwid|device_id|did|uid|mid|sid|sid_l|u|sdk_sid|seqid|""" +
        """sk|flvsk|hls_sk|volcSecret|k|oi|client_ip|tencent_test_client_ip|dispatch_from|trid|site|""" +
        """user_unique_id|unique_id|internal_ext|wss_push_did|t_id|cursor|kw|keyword|query|q"""

    // URL values can contain commas, semicolons and encoded fields. Mask before
    // handling free text, where those characters delimit cookies and log fields.
    private val privateQueryRegex = Regex("""(?i)([?&](?:$PRIVATE_KEYS)=)[^&#\s"]*""")
    private val secretKeyEqualsRegex = Regex(
        """(?i)(?<![A-Za-z0-9_.?&-])($PRIVATE_KEYS)\s*=\s*[^&\s;,'"\]}]*"""
    )
    private val secretJsonFieldRegex = Regex(
        """(?i)"($PRIVATE_KEYS|token|signature|sign|msToken)"\s*:\s*(?:"(?:[^"\\\r\n]++|\\.)*+"?|[-+\d.eE]+)"""
    )
    // Addresses in OkHttp exceptions can include both the client and the remote
    // socket. Preserve hosts, ports, the exception type and elapsed time.
    private val ipAddressRegex = Regex(
        """(?i)(?<![\w.])(?:\d{1,3}\.){3}\d{1,3}(?![\w.])|""" +
            """\[[0-9a-f:.]*:[0-9a-f:.]+(?:%[\w.-]+)?]|(?<=/)(?=[0-9a-f:]*:[0-9a-f:]*:)[0-9a-f:]+(?:%[\w.-]+)?"""
    )

    // Stream anti-hotlink / ephemeral signature query params (partially redacted in URLs so
    // engineers can still correlate token rotation across FLV/HLS renewals without leaking usable URLs).
    private val streamSignatureQueryRegex = Regex(
        pattern = """(?i)([?&])(wsSecret|txSecret|hwSecret|aliSecret|wsAuth|dna|x-signature|Policy|Signature|Key-Pair-Id|hdnts|hyau|auth|auth_key|sign|hexsign|w_rid|upsig|fm|fs|token|jwt|secret|sig|a_bogus|msToken|__NS_hxfalcon)=([^&#\s]+)"""
    )

    // Long opaque capability blobs in URL path segments immediately before HLS/media extensions
    // (e.g. Twitch /v1/playlist/<900-char>.m3u8, CloudFront /v1/segment/<800-char>.ts, AWS IVS tokens).
    private val urlPathExtensionCapabilityRegex = Regex(
        pattern = """(?i)(?<!/)/([A-Za-z0-9._~+-]{48,})={0,2}(\.(?:m3u8|ts|m4s|mp4|aac|cmfv|cmfa))(?=[/?#\s'"<>)\]},;]|$)"""
    )

    // Long opaque capability blobs immediately after /playlist/ or /segment/ even without a media extension.
    private val urlPathDirCapabilityRegex = Regex(
        pattern = """(?i)(/(?:playlist|segment)/)([A-Za-z0-9._~+-]{48,})={0,2}(?=[/?#\s'"<>)\]},;]|$)"""
    )

    // R8 release stacktrace map IDs (64-char SHA-256 hex -> compact 8-char prefix so logs stay
    // readable and never trigger pastebin hash-spam heuristics)
    private val r8MapIdRegex = Regex(
        pattern = """\br8-map-id-([0-9a-fA-F]{8})[0-9a-fA-F]{24,}\b"""
    )

    /**
     * Scrubs all known credentials, cookies, and tokens from an arbitrary log string.
     */
    fun sanitize(input: String?): String {
        if (input.isNullOrEmpty()) return ""
        if (!input.contains('=') && !input.contains(':') && !input.contains('/') &&
            !input.contains('.') && !input.contains('_') && !input.contains("r8-map-id-") &&
            !input.contains("Bearer", ignoreCase = true)
        ) return input
        var out = input
        out = r8MapIdRegex.replace(out) { m ->
            "r8-map-id-${m.groupValues[1]}"
        }
        out = authorizationHeaderRegex.replace(out) { m ->
            "${m.groupValues[1]}${m.groupValues[2]} ***"
        }
        out = standaloneBearerRegex.replace(out) { m ->
            "${m.groupValues[1]} ***"
        }
        out = rawGithubPatRegex.replace(out, "***")
        out = secretHeaderColonRegex.replace(out) { m ->
            "${m.groupValues[1]}: ***"
        }
        out = privateQueryRegex.replace(out) { m -> "${m.groupValues[1]}***" }
        out = secretJsonFieldRegex.replace(out) { m ->
            "\"${m.groupValues[1]}\":\"***\""
        }
        out = secretKeyEqualsRegex.replace(out) { m ->
            "${m.groupValues[1]}=***"
        }
        out = compactUrlCapabilityPaths(out)
        out = redactStreamQuerySignatures(out)
        return ipAddressRegex.replace(out, "<ip>")
    }

    /**
     * Scrubs full credentials from [url], compacts long signed HLS capability path segments,
     * and partially redacts ephemeral stream signature query parameters.
     */
    fun sanitizeUrl(url: String?): String = sanitize(url)

    private fun compactUrlCapabilityPaths(text: String): String {
        var compacted = urlPathExtensionCapabilityRegex.replace(text) { m ->
            val token = m.groupValues[1]
            val ext = m.groupValues[2]
            "/${token.take(8)}...***$ext"
        }
        compacted = urlPathDirCapabilityRegex.replace(compacted) { m ->
            val dirPrefix = m.groupValues[1]
            val token = m.groupValues[2]
            "$dirPrefix${token.take(8)}...***"
        }
        return compacted
    }

    private fun redactStreamQuerySignatures(text: String): String {
        return streamSignatureQueryRegex.replace(text) { m ->
            val prefix = m.groupValues[1]
            val key = m.groupValues[2]
            val rawVal = m.groupValues[3]
            val masked = when {
                rawVal == "***" || (rawVal.length == 10 && rawVal.endsWith("...***")) -> rawVal
                rawVal.length > 8 -> "${rawVal.take(4)}...***"
                else -> "***"
            }
            "$prefix$key=$masked"
        }
    }
}
