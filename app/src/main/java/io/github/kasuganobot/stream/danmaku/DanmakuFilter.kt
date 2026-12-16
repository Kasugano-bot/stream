package io.github.kasuganobot.stream.danmaku

import io.github.kasuganobot.stream.core.model.DanmakuFilters
import io.github.kasuganobot.stream.core.model.DanmakuMessage
import io.github.kasuganobot.stream.core.model.DanmakuType
import io.github.kasuganobot.stream.core.model.Platform
import java.util.Locale

/** Constructed on room entry or a rules change. Both chat surfaces share this decision. */
internal class DanmakuFilter(rules: DanmakuFilters, platform: Platform) {
    private val active = rules.enabled
    private val hideSystem = rules.hideSystem
    private val hideSuperChat = rules.hideSuperChat
    private val keywords = rules.keywords.map { it.trim().lowercase(Locale.ROOT) }.filter { it.isNotEmpty() }
    private val names = rules.nicknames.asSequence().filter { it.platform == null || it.platform == platform }
        .map { it.name.trim().lowercase(Locale.ROOT) }.filter { it.isNotEmpty() }.toHashSet()

    fun blocks(message: DanmakuMessage): Boolean {
        if (!active) return false
        if (hideSystem && message.type == DanmakuType.SYSTEM) return true
        if (hideSuperChat && message.type == DanmakuType.SUPER_CHAT) return true
        if (names.isNotEmpty() && message.userName.trim().lowercase(Locale.ROOT) in names) return true
        if (keywords.isEmpty()) return false
        val content = message.content.lowercase(Locale.ROOT)
        return keywords.any { it in content }
    }
}
