package io.github.kasuganobot.stream.updater

import java.util.Locale

/**
 * Pure Kotlin semantic version comparator for GitHub Release tags and Android `versionName`s.
 *
 * Rules:
 * - Strips leading `v`/`V` prefixes (e.g. `v1.2.0` -> `1.2.0`) and ignores SemVer `+build` metadata.
 * - Compares numeric dot-separated segments numerically (`1.2.0 > 1.1.9 > 1.0.0 > 0.9.0`, `1.10.0 > 1.2.0`),
 *   treating omitted trailing numeric segments as `0` (`1.2 == 1.2.0`).
 * - Treats stable releases as strictly newer than pre-releases of the same base version
 *   (`1.0.0 > 1.0.0-rc.1 > 1.0.0-beta.2 > 1.0.0-alpha.1`).
 * - `compareVersions(current, latestTag)` returns:
 *   - `< 0` when `current < latestTag` (update available)
 *   - `0` when `current == latestTag` (up to date)
 *   - `> 0` when `current > latestTag` (current build is ahead of release tag)
 */
object VersionComparator : Comparator<String> {

    private data class ParsedVersion(
        val numericSegments: List<Long>,
        val preReleaseTokens: List<String>
    )

    override fun compare(a: String, b: String): Int = compareVersions(a, b)

    fun compareVersions(current: String, latestTag: String): Int {
        val left = parse(current)
        val right = parse(latestTag)

        val maxCoreLen = maxOf(left.numericSegments.size, right.numericSegments.size)
        for (i in 0 until maxCoreLen) {
            val lVal = left.numericSegments.getOrElse(i) { 0L }
            val rVal = right.numericSegments.getOrElse(i) { 0L }
            if (lVal != rVal) {
                return lVal.compareTo(rVal)
            }
        }

        val lPre = left.preReleaseTokens
        val rPre = right.preReleaseTokens
        if (lPre.isEmpty() && rPre.isEmpty()) return 0
        if (lPre.isEmpty()) return 1 // Stable > pre-release
        if (rPre.isEmpty()) return -1 // Pre-release < stable

        val minPreLen = minOf(lPre.size, rPre.size)
        for (i in 0 until minPreLen) {
            val cmp = comparePreReleaseToken(lPre[i], rPre[i])
            if (cmp != 0) return cmp
        }
        return lPre.size.compareTo(rPre.size)
    }

    fun isUpdateAvailable(current: String, latestTag: String): Boolean {
        return compareVersions(current, latestTag) < 0
    }

    fun normalizeVersion(raw: String): String {
        var cleaned = raw.trim()
        if (cleaned.isEmpty()) return ""
        if ((cleaned.startsWith('v') || cleaned.startsWith('V')) &&
            cleaned.length > 1 &&
            cleaned[1].isDigit()
        ) {
            cleaned = cleaned.substring(1)
        } else {
            val firstDigit = cleaned.indexOfFirst { it.isDigit() }
            if (firstDigit > 0) {
                cleaned = cleaned.substring(firstDigit)
            }
        }
        return cleaned
    }

    private fun parse(raw: String): ParsedVersion {
        val withoutBuildMeta = normalizeVersion(raw).substringBefore('+').trim()
        if (withoutBuildMeta.isEmpty()) {
            return ParsedVersion(listOf(0L), emptyList())
        }

        val dashIndex = withoutBuildMeta.indexOf('-')
        val corePart = if (dashIndex >= 0) withoutBuildMeta.substring(0, dashIndex) else withoutBuildMeta
        val prePart = if (dashIndex >= 0) withoutBuildMeta.substring(dashIndex + 1) else ""

        val coreNumbers = ArrayList<Long>(4)
        val extraPreTokens = ArrayList<String>(2)

        for (segment in corePart.split('.')) {
            val trimmed = segment.trim()
            if (trimmed.isEmpty()) {
                coreNumbers.add(0L)
                continue
            }
            val digitLen = trimmed.takeWhile { it.isDigit() }.length
            if (digitLen == trimmed.length) {
                coreNumbers.add(trimmed.toLongOrNull() ?: 0L)
            } else if (digitLen > 0) {
                coreNumbers.add(trimmed.substring(0, digitLen).toLongOrNull() ?: 0L)
                val trailingLabel = trimmed.substring(digitLen)
                extraPreTokens.addAll(tokenizePreRelease(trailingLabel))
            } else {
                extraPreTokens.addAll(tokenizePreRelease(trimmed))
            }
        }

        if (coreNumbers.isEmpty()) {
            coreNumbers.add(0L)
        }

        val preTokens = buildList {
            addAll(extraPreTokens)
            if (prePart.isNotEmpty()) {
                addAll(tokenizePreRelease(prePart))
            }
        }

        return ParsedVersion(coreNumbers, preTokens)
    }

    private fun tokenizePreRelease(rawPre: String): List<String> {
        val tokens = ArrayList<String>()
        val current = StringBuilder()
        var lastWasDigit: Boolean? = null

        fun flush() {
            if (current.isNotEmpty()) {
                tokens.add(current.toString())
                current.setLength(0)
            }
            lastWasDigit = null
        }

        for (ch in rawPre) {
            if (ch == '.' || ch == '-' || ch == '_') {
                flush()
                continue
            }
            val isDigit = ch.isDigit()
            if (lastWasDigit != null && lastWasDigit != isDigit) {
                flush()
            }
            current.append(ch)
            lastWasDigit = isDigit
        }
        flush()
        return tokens
    }

    private fun comparePreReleaseToken(a: String, b: String): Int {
        val aNum = a.toLongOrNull()
        val bNum = b.toLongOrNull()
        if (aNum != null && bNum != null) {
            return aNum.compareTo(bNum)
        }
        if (aNum != null) return -1
        if (bNum != null) return 1

        val aStage = stageRank(a)
        val bStage = stageRank(b)
        if (aStage != null && bStage != null) {
            return aStage.compareTo(bStage)
        }
        // Known pre-release stages (dev/nightly/alpha/pre/beta/milestone/rc) rank deterministically
        // above unknown/ad-hoc non-numeric labels (e.g. `1.0.0-rc.1 > 1.0.0-zeta.1`).
        if (aStage != null) return 1
        if (bStage != null) return -1
        return a.lowercase(Locale.ROOT).compareTo(b.lowercase(Locale.ROOT))
    }

    private fun stageRank(token: String): Int? = when (token.lowercase(Locale.ROOT)) {
        "dev", "devel" -> 10
        "nightly", "snapshot" -> 15
        "alpha", "a" -> 20
        "pre", "preview" -> 25
        "beta", "b" -> 30
        "milestone", "m" -> 35
        "rc", "cr" -> 40
        else -> null
    }
}
