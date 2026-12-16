package io.github.kasuganobot.stream.core.model

/**
 * A checked, device-credential-free snapshot. A missing field in an old backup is
 * distinct from an explicitly empty list. Keep only the decoded data until the user confirms.
 */
class BackupPreview internal constructor(
    internal val preferences: AppPreferences?,
    internal val filters: DanmakuFilters?,
    internal val followed: List<LiveRoom>?,
    internal val groups: List<FollowGroup>?,
    internal val categories: List<LiveCategory>?,
    internal val history: List<LiveRoom>?,
    internal val searches: List<String>?
) {
    val hasSettings = preferences != null
    val followedCount = followed?.size
    val groupCount = groups?.size
    val categoryCount = categories?.size
    val historyCount = history?.size
    val searchCount = searches?.size
    val keywordCount = filters?.keywords?.size
    val nicknameCount = filters?.nicknames?.size
}
