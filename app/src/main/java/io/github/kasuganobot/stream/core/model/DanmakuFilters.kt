package io.github.kasuganobot.stream.core.model

import java.util.Locale
import kotlinx.serialization.Serializable

@Serializable
data class MutedNickname(val name: String, val platform: Platform? = null)

@Serializable
data class DanmakuFilters(
    val enabled: Boolean = true,
    val keywords: List<String> = emptyList(),
    val nicknames: List<MutedNickname> = emptyList(),
    val hideSystem: Boolean = false,
    val hideSuperChat: Boolean = false
) {
    /** Validate imports before any repository is changed. No user-provided regex. */
    fun normalized(): DanmakuFilters {
        require(keywords.size <= MAX_RULES && nicknames.size <= MAX_RULES) { "每类屏蔽规则最多 $MAX_RULES 条" }
        fun clean(raw: String): String {
            val value = raw.trim()
            require(value.isNotEmpty() && value.length <= MAX_LENGTH && value.none { it.isISOControl() }) {
                "请输入 1 至 $MAX_LENGTH 个字符，不能包含换行或控制字符"
            }
            return value
        }
        return copy(
            keywords = keywords.map(::clean).distinctBy { it.lowercase(Locale.ROOT) },
            nicknames = nicknames.map { it.copy(name = clean(it.name)) }
                .distinctBy { it.platform to it.name.lowercase(Locale.ROOT) }
        )
    }

    /** Deduplicate before the combined limit check so merging the same backup is idempotent. */
    internal fun mergedWith(incoming: DanmakuFilters): DanmakuFilters {
        val hasLocalRules = keywords.isNotEmpty() || nicknames.isNotEmpty() || hideSystem || hideSuperChat
        return copy(
            enabled = if (hasLocalRules) enabled else incoming.enabled,
            keywords = (keywords + incoming.keywords).distinctBy { it.lowercase(Locale.ROOT) },
            nicknames = (nicknames + incoming.nicknames).distinctBy { it.platform to it.name.lowercase(Locale.ROOT) },
            hideSystem = hideSystem || incoming.hideSystem,
            hideSuperChat = hideSuperChat || incoming.hideSuperChat
        ).normalized()
    }

    companion object {
        const val MAX_LENGTH = 64
        const val MAX_RULES = 100
    }
}
