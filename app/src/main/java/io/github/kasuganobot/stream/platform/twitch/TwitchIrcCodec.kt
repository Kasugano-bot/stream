package io.github.kasuganobot.stream.platform.twitch

import io.github.kasuganobot.stream.core.model.DanmakuMessage
import io.github.kasuganobot.stream.core.model.DanmakuType
import io.github.kasuganobot.stream.core.model.Platform
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/**
 * Pure Kotlin IRCv3 WebSocket frame codec for Twitch TMI (`wss://irc-ws.chat.twitch.tv:443`).
 *
 * Handles:
 * - Multi-line `\r\n` WebSocket frame splitting.
 * - Single-pass IRCv3 tag unescaping (`\s` -> `' '`, `\:` / `\;` -> `';'`, `\\` -> `'\\'`, `\r`/`\n` ignored).
 * - `PING` -> immediate `PONG` response generation.
 * - `366` / `ROOMSTATE` / `JOIN` -> session connected signal.
 * - `PRIVMSG` -> `\u0001ACTION ...\u0001` unwrapping, `#RRGGBB` color parsing (default `0xFFFFFF`),
 *   and Cheer `bits > 0` mapping to [DanmakuType.SUPER_CHAT] (`"${bits} Bits"`).
 * - `USERNOTICE` (`sub`, `resub`, `subgift`, `submysterygift`, `raid`, `announcement`, etc.) ->
 *   [DanmakuType.SUPER_CHAT] or [DanmakuType.SYSTEM].
 */
object TwitchIrcCodec {

    const val DEFAULT_COLOR_RGB: Int = 0xFFFFFF
    private const val CTCP_ACTION_PREFIX = "\u0001ACTION "
    private const val CTCP_MARKER = "\u0001"

    private val messageIdGen = AtomicLong(1L)

    sealed interface TwitchIrcAction {
        data class ReplyPong(val pongLine: String) : TwitchIrcAction
        data object SessionJoined : TwitchIrcAction
        data class ChatDanmaku(val message: DanmakuMessage) : TwitchIrcAction
        data object ReconnectRequested : TwitchIrcAction
        data class NoticeError(val reason: String) : TwitchIrcAction
    }

    data class ParsedIrcLine(
        val tags: Map<String, String>,
        val prefix: String,
        val command: String,
        val params: List<String>,
        val trailing: String,
        val rawRemainderAfterCommand: String
    )

    /**
     * Splits a single WebSocket text frame by `\r\n` / `\n` and decodes every IRCv3 command in order.
     */
    fun parseFrame(
        frameText: String,
        targetChannelLogin: String? = null,
        nowMs: Long = System.currentTimeMillis()
    ): List<TwitchIrcAction> {
        if (frameText.isEmpty()) return emptyList()
        val normalizedTarget = targetChannelLogin?.trim()?.removePrefix("#")?.lowercase(Locale.ROOT)
        val actions = ArrayList<TwitchIrcAction>(4)

        var lineStart = 0
        val len = frameText.length
        while (lineStart < len) {
            var lineEnd = frameText.indexOf('\n', lineStart)
            if (lineEnd < 0) lineEnd = len
            var trimmedEnd = lineEnd
            while (trimmedEnd > lineStart && (frameText[trimmedEnd - 1] == '\r' || frameText[trimmedEnd - 1] == '\n')) {
                trimmedEnd--
            }
            if (trimmedEnd > lineStart) {
                val rawLine = frameText.substring(lineStart, trimmedEnd)
                parseSingleLineAction(rawLine, normalizedTarget, nowMs)?.let { actions.add(it) }
            }
            lineStart = lineEnd + 1
        }
        return actions
    }

    internal fun parseSingleLineAction(
        rawLine: String,
        normalizedTargetChannel: String? = null,
        nowMs: Long = System.currentTimeMillis()
    ): TwitchIrcAction? {
        val parsed = parseIrcLine(rawLine) ?: return null
        return when (parsed.command) {
            "PING" -> {
                val arg = parsed.rawRemainderAfterCommand.trim()
                val pongLine = if (arg.isNotEmpty()) "PONG $arg" else "PONG :tmi.twitch.tv"
                TwitchIrcAction.ReplyPong(pongLine)
            }
            "366", "ROOMSTATE", "JOIN" -> {
                if (!matchesTargetChannelIfPresent(parsed.params, normalizedTargetChannel)) {
                    null
                } else {
                    TwitchIrcAction.SessionJoined
                }
            }
            "PRIVMSG" -> {
                if (!matchesTargetChannelIfPresent(parsed.params, normalizedTargetChannel)) {
                    return null
                }
                decodePrivmsg(parsed, nowMs)?.let { TwitchIrcAction.ChatDanmaku(it) }
            }
            "USERNOTICE" -> {
                if (!matchesTargetChannelIfPresent(parsed.params, normalizedTargetChannel)) {
                    return null
                }
                decodeUserNotice(parsed, nowMs)?.let { TwitchIrcAction.ChatDanmaku(it) }
            }
            "RECONNECT" -> TwitchIrcAction.ReconnectRequested
            "NOTICE" -> {
                val msgId = parsed.tags["msg-id"].orEmpty().lowercase(Locale.ROOT)
                val text = parsed.trailing.trim()
                if (
                    text.contains("Login authentication failed", ignoreCase = true) ||
                    text.contains("Improperly formatted auth", ignoreCase = true) ||
                    msgId == "msg_channel_suspended"
                ) {
                    TwitchIrcAction.NoticeError(text.ifBlank { msgId })
                } else {
                    null
                }
            }
            else -> null
        }
    }

    private fun matchesTargetChannelIfPresent(
        params: List<String>,
        normalizedTargetChannel: String?
    ): Boolean {
        if (normalizedTargetChannel.isNullOrBlank()) return true
        val chanParam = params.firstOrNull { it.startsWith("#") } ?: return true
        return chanParam.removePrefix("#").equals(normalizedTargetChannel, ignoreCase = true)
    }

    private fun decodePrivmsg(parsed: ParsedIrcLine, nowMs: Long): DanmakuMessage? {
        val content = stripActionWrapper(parsed.trailing).trim()
        if (content.isEmpty()) return null

        val prefixNick = extractNickFromPrefix(parsed.prefix)
        val userName = parsed.tags["display-name"]
            .orEmpty()
            .trim()
            .ifBlank { prefixNick }
            .ifBlank { parsed.tags["login"].orEmpty().trim() }
            .ifBlank { "TwitchUser" }

        val colorRgb = parseHexColor(parsed.tags["color"]) ?: DEFAULT_COLOR_RGB
        val bits = parsed.tags["bits"]?.trim()?.toLongOrNull() ?: 0L
        val (type, priceText) = if (bits > 0L) {
            DanmakuType.SUPER_CHAT to "$bits Bits"
        } else {
            DanmakuType.SCROLL to null
        }
        val timestampMs = parsed.tags["tmi-sent-ts"]?.trim()?.toLongOrNull() ?: nowMs

        return DanmakuMessage(
            id = messageIdGen.getAndIncrement(),
            platform = Platform.TWITCH,
            userName = userName,
            content = content,
            colorRgb = colorRgb,
            type = type,
            priceText = priceText,
            timestampMs = timestampMs
        )
    }

    private fun decodeUserNotice(parsed: ParsedIrcLine, nowMs: Long): DanmakuMessage? {
        val msgId = parsed.tags["msg-id"].orEmpty().trim().lowercase(Locale.ROOT)
        val systemMsg = parsed.tags["system-msg"].orEmpty().trim()
        val comment = stripActionWrapper(parsed.trailing).trim()
        val prefixNick = extractNickFromPrefix(parsed.prefix)

        val isPaidNotice = msgId in PAID_USERNOTICE_IDS
        val type = if (isPaidNotice) DanmakuType.SUPER_CHAT else DanmakuType.SYSTEM

        val fallbackSystemText = if (msgId == "raid" && systemMsg.isEmpty()) {
            val raider = parsed.tags["msg-param-displayName"]
                .orEmpty()
                .trim()
                .ifBlank { parsed.tags["msg-param-login"].orEmpty().trim() }
                .ifBlank { parsed.tags["display-name"].orEmpty().trim() }
                .ifBlank { "频道" }
            val viewers = parsed.tags["msg-param-viewerCount"]?.trim().orEmpty()
            if (viewers.isNotEmpty()) "$raider 发起 Raid ($viewers 人)" else "$raider 发起 Raid"
        } else {
            ""
        }

        val effectiveSystemMsg = systemMsg.ifBlank { fallbackSystemText }
        val content = when {
            effectiveSystemMsg.isNotEmpty() && comment.isNotEmpty() && effectiveSystemMsg != comment ->
                "$effectiveSystemMsg: $comment"
            effectiveSystemMsg.isNotEmpty() -> effectiveSystemMsg
            else -> comment
        }
        if (content.isEmpty()) return null

        val userName = when {
            msgId == "raid" -> parsed.tags["msg-param-displayName"]
                .orEmpty()
                .trim()
                .ifBlank { parsed.tags["display-name"].orEmpty().trim() }
                .ifBlank { parsed.tags["msg-param-login"].orEmpty().trim() }
                .ifBlank { "Twitch 系统" }
            else -> parsed.tags["display-name"]
                .orEmpty()
                .trim()
                .ifBlank { parsed.tags["login"].orEmpty().trim() }
                .ifBlank { prefixNick }
                .ifBlank { if (isPaidNotice) "TwitchUser" else "Twitch 系统" }
        }

        val priceText = if (isPaidNotice) formatPaidNoticePriceText(msgId, parsed.tags) else null
        val colorRgb = parseHexColor(parsed.tags["color"])
            ?: if (isPaidNotice) 0x9146FF else DEFAULT_COLOR_RGB
        val timestampMs = parsed.tags["tmi-sent-ts"]?.trim()?.toLongOrNull() ?: nowMs

        return DanmakuMessage(
            id = messageIdGen.getAndIncrement(),
            platform = Platform.TWITCH,
            userName = userName,
            content = content,
            colorRgb = colorRgb,
            type = type,
            priceText = priceText,
            timestampMs = timestampMs
        )
    }

    private val PAID_USERNOTICE_IDS = setOf(
        "sub",
        "resub",
        "subgift",
        "anonsubgift",
        "submysterygift",
        "giftpaidupgrade",
        "anongiftpaidupgrade",
        "primepaidupgrade",
        "standardpayforward",
        "communitypayforward",
        "bitsbadgetier",
        "charitydonation"
    )

    private fun formatPaidNoticePriceText(msgId: String, tags: Map<String, String>): String {
        val planLabel = when (tags["msg-param-sub-plan"]?.trim()) {
            "Prime" -> "Prime Sub"
            "2000" -> "Tier 2 Sub"
            "3000" -> "Tier 3 Sub"
            else -> "Sub"
        }
        return when (msgId) {
            "sub" -> planLabel
            "resub" -> {
                val months = tags["msg-param-cumulative-months"]?.trim()?.toIntOrNull()
                    ?: tags["msg-param-months"]?.trim()?.toIntOrNull()
                if (months != null && months > 0) "Resub ×$months" else "Resub"
            }
            "subgift", "anonsubgift" -> {
                val giftMonths = tags["msg-param-gift-months"]?.trim()?.toIntOrNull()
                if (giftMonths != null && giftMonths > 1) "Gift Sub ×$giftMonths" else "Gift Sub"
            }
            "submysterygift" -> {
                val count = tags["msg-param-mass-gift-count"]?.trim()?.toIntOrNull()
                if (count != null && count > 0) "Gift Sub ×$count" else "Gift Sub"
            }
            "bitsbadgetier" -> {
                val threshold = tags["msg-param-threshold"]?.trim()
                if (!threshold.isNullOrEmpty()) "$threshold Bits" else "Bits"
            }
            else -> planLabel
        }
    }

    internal fun parseIrcLine(rawLine: String): ParsedIrcLine? {
        var idx = 0
        val len = rawLine.length
        while (idx < len && rawLine[idx] == ' ') idx++
        if (idx >= len) return null

        // 1. Optional @tags
        val tags: Map<String, String> = if (rawLine[idx] == '@') {
            val spaceIdx = rawLine.indexOf(' ', idx + 1)
            if (spaceIdx < 0) return null
            val parsedTags = parseTagsSection(rawLine.substring(idx + 1, spaceIdx))
            idx = spaceIdx + 1
            while (idx < len && rawLine[idx] == ' ') idx++
            parsedTags
        } else {
            emptyMap()
        }
        if (idx >= len) return null

        // 2. Optional :prefix
        val prefix: String = if (rawLine[idx] == ':') {
            val spaceIdx = rawLine.indexOf(' ', idx + 1)
            if (spaceIdx < 0) return null
            val p = rawLine.substring(idx + 1, spaceIdx)
            idx = spaceIdx + 1
            while (idx < len && rawLine[idx] == ' ') idx++
            p
        } else {
            ""
        }
        if (idx >= len) return null

        // 3. Command
        val cmdEnd = rawLine.indexOf(' ', idx).let { if (it < 0) len else it }
        val command = rawLine.substring(idx, cmdEnd).uppercase(Locale.ROOT)
        if (command.isEmpty()) return null

        val rawRemainderAfterCommand = if (cmdEnd < len) rawLine.substring(cmdEnd + 1) else ""
        idx = cmdEnd
        while (idx < len && rawLine[idx] == ' ') idx++

        // 4. Middle params & trailing :message
        val params = ArrayList<String>(2)
        var trailing = ""
        while (idx < len) {
            if (rawLine[idx] == ':') {
                trailing = rawLine.substring(idx + 1)
                break
            }
            val nextSpace = rawLine.indexOf(' ', idx)
            if (nextSpace < 0) {
                params.add(rawLine.substring(idx))
                break
            } else {
                params.add(rawLine.substring(idx, nextSpace))
                idx = nextSpace + 1
                while (idx < len && rawLine[idx] == ' ') idx++
            }
        }

        return ParsedIrcLine(
            tags = tags,
            prefix = prefix,
            command = command,
            params = params,
            trailing = trailing,
            rawRemainderAfterCommand = rawRemainderAfterCommand
        )
    }

    internal fun parseTagsSection(rawTags: String): Map<String, String> {
        if (rawTags.isEmpty()) return emptyMap()
        val map = LinkedHashMap<String, String>()
        var start = 0
        val len = rawTags.length
        while (start <= len) {
            var semi = rawTags.indexOf(';', start)
            if (semi < 0) semi = len
            if (semi > start) {
                val eq = rawTags.indexOf('=', start)
                if (eq in start until semi) {
                    val key = rawTags.substring(start, eq)
                    val rawVal = rawTags.substring(eq + 1, semi)
                    if (key.isNotEmpty()) {
                        map[key] = unescapeTagValue(rawVal)
                    }
                } else {
                    val key = rawTags.substring(start, semi)
                    if (key.isNotEmpty()) {
                        map[key] = ""
                    }
                }
            }
            if (semi == len) break
            start = semi + 1
        }
        return map
    }

    /**
     * Single-pass IRCv3 tag value unescaper:
     * - `\s` -> `' '`
     * - `\:` and `\;` -> `';'`
     * - `\\` -> `'\\'`
     * - `\r` and `\n` (both escape sequences and raw CR/LF chars) -> ignored
     */
    fun unescapeTagValue(raw: String): String {
        if (!raw.contains('\\') && !raw.contains('\r') && !raw.contains('\n')) {
            return raw
        }
        val sb = StringBuilder(raw.length)
        var i = 0
        val len = raw.length
        while (i < len) {
            when (val ch = raw[i]) {
                '\r', '\n' -> Unit
                '\\' -> {
                    if (i + 1 < len) {
                        when (val next = raw[i + 1]) {
                            's' -> sb.append(' ')
                            ':', ';' -> sb.append(';')
                            '\\' -> sb.append('\\')
                            'r', 'n' -> Unit
                            else -> sb.append(next)
                        }
                        i++
                    }
                }
                else -> sb.append(ch)
            }
            i++
        }
        return sb.toString()
    }

    /**
     * Unwraps IRC CTCP `/me` messages (`\u0001ACTION ...\u0001`).
     */
    fun stripActionWrapper(raw: String): String {
        if (raw.startsWith(CTCP_ACTION_PREFIX)) {
            val withoutPrefix = raw.substring(CTCP_ACTION_PREFIX.length)
            return if (withoutPrefix.endsWith(CTCP_MARKER)) {
                withoutPrefix.substring(0, withoutPrefix.length - CTCP_MARKER.length)
            } else {
                withoutPrefix
            }
        }
        if (raw == "\u0001ACTION\u0001" || raw == "\u0001ACTION") {
            return ""
        }
        return raw
    }

    /**
     * Parses `#RRGGBB` (or `RRGGBB` / `#RGB`) hex color tag into `0xRRGGBB`, returning `null` if blank or invalid.
     */
    fun parseHexColor(raw: String?): Int? {
        if (raw.isNullOrBlank()) return null
        val cleaned = raw.trim().removePrefix("#")
        return when (cleaned.length) {
            6 -> cleaned.toIntOrNull(16)?.and(0xFFFFFF)
            3 -> {
                val r = cleaned[0].digitToIntOrNull(16) ?: return null
                val g = cleaned[1].digitToIntOrNull(16) ?: return null
                val b = cleaned[2].digitToIntOrNull(16) ?: return null
                ((r * 17) shl 16) or ((g * 17) shl 8) or (b * 17)
            }
            else -> null
        }
    }

    private fun extractNickFromPrefix(prefix: String): String {
        if (prefix.isEmpty()) return ""
        val bangIdx = prefix.indexOf('!')
        if (bangIdx > 0) {
            return prefix.substring(0, bangIdx).trim()
        }
        val atIdx = prefix.indexOf('@')
        if (atIdx > 0) {
            return prefix.substring(0, atIdx).trim()
        }
        return ""
    }
}
