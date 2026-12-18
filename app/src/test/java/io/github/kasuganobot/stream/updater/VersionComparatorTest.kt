package io.github.kasuganobot.stream.updater

import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VersionComparatorTest {

    @Test
    fun `compareVersions orders numeric semantic versions accurately`() {
        assertTrue(VersionComparator.compareVersions("1.2.0", "1.1.9") > 0)
        assertTrue(VersionComparator.compareVersions("1.1.9", "1.0.0") > 0)
        assertTrue(VersionComparator.compareVersions("1.0.0", "0.9.0") > 0)
        assertTrue(VersionComparator.compareVersions("1.10.0", "1.2.0") > 0)
        assertTrue(VersionComparator.compareVersions("0.9.0", "1.0.0") < 0)
    }

    @Test
    fun `compareVersions strips leading v or V and trailing zero differences`() {
        assertEquals(0, VersionComparator.compareVersions("1.0.0", "v1.0.0"))
        assertEquals(0, VersionComparator.compareVersions("V1.2.3", "v1.2.3"))
        assertEquals(0, VersionComparator.compareVersions("1.2", "v1.2.0"))
        assertEquals(0, VersionComparator.compareVersions("1.0.0+20261214", "v1.0.0+build2"))
        assertTrue(VersionComparator.compareVersions("1.0.0", "V1.0.1") < 0)
    }

    @Test
    fun `compareVersions treats stable version greater than beta or rc of same base`() {
        assertTrue(VersionComparator.compareVersions("1.0.0", "1.0.0-beta") > 0)
        assertTrue(VersionComparator.compareVersions("1.0.0", "1.0.0-beta.1") > 0)
        assertTrue(VersionComparator.compareVersions("1.0.0", "1.0.0-rc.1") > 0)
        assertTrue(VersionComparator.compareVersions("1.0.0-rc.1", "1.0.0") < 0)

        // Newer base pre-release is still newer than older stable
        assertTrue(VersionComparator.compareVersions("1.0.0", "v1.1.0-beta.1") < 0)
    }

    @Test
    fun `compareVersions orders pre-release stages and numeric counters properly`() {
        val unsorted = listOf(
            "v1.2.0",
            "1.0.0-beta.2",
            "0.9.0",
            "V1.0.0",
            "1.0.0-rc.1",
            "1.1.9",
            "1.0.0-beta.10",
            "1.0.0-alpha.1",
            "1.0.0-rc.2"
        )

        val sortedAscending = unsorted.sortedWith(VersionComparator)
        assertEquals(
            listOf(
                "0.9.0",
                "1.0.0-alpha.1",
                "1.0.0-beta.2",
                "1.0.0-beta.10",
                "1.0.0-rc.1",
                "1.0.0-rc.2",
                "V1.0.0",
                "1.1.9",
                "v1.2.0"
            ),
            sortedAscending
        )
    }

    @Test
    fun `isUpdateAvailable detects newer tags cleanly`() {
        assertTrue(VersionComparator.isUpdateAvailable("1.0.0", "v1.0.1"))
        assertTrue(VersionComparator.isUpdateAvailable("1.0.0-rc.1", "v1.0.0"))
        assertFalse(VersionComparator.isUpdateAvailable("1.0.0", "v1.0.0"))
        assertFalse(VersionComparator.isUpdateAvailable("1.2.0", "v1.1.9"))
        assertFalse(VersionComparator.isUpdateAvailable("1.0.0", "v1.0.0-rc.2"))
    }

    @Test
    fun `compareVersions ranks known pre-release stages deterministically against unknown labels and uses Locale ROOT`() {
        // Known stages (alpha/beta/milestone/rc) must rank strictly higher than unknown pre-release labels like 'zeta',
        // instead of falling through to raw ASCII comparison where 'z' > 'r' would invert rc vs zeta.
        assertTrue(VersionComparator.compareVersions("1.0.0-rc.1", "1.0.0-zeta.1") > 0)
        assertTrue(VersionComparator.compareVersions("1.0.0-zeta.1", "1.0.0-rc.1") < 0)
        assertTrue(VersionComparator.compareVersions("1.0.0-alpha.1", "1.0.0-zeta.1") > 0)
        assertTrue(VersionComparator.compareVersions("1.0.0-zeta.1", "1.0.0-alpha.1") < 0)

        val mixed = listOf(
            "1.0.0",
            "1.0.0-zeta.1",
            "1.0.0-rc.1",
            "1.0.0-alpha.1",
            "1.0.0-beta.1",
            "1.0.0-custom.2",
            "1.0.0-1"
        )
        assertEquals(
            listOf(
                "1.0.0-1",
                "1.0.0-custom.2",
                "1.0.0-zeta.1",
                "1.0.0-alpha.1",
                "1.0.0-beta.1",
                "1.0.0-rc.1",
                "1.0.0"
            ),
            mixed.sortedWith(VersionComparator)
        )

        // Verify uppercase 'I' in MILESTONE / NIGHTLY normalizes via Locale.ROOT even under Turkish default locale
        val previousLocale = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"))
            assertEquals(0, VersionComparator.compareVersions("1.0.0-MILESTONE.1", "1.0.0-milestone.1"))
            assertEquals(0, VersionComparator.compareVersions("1.0.0-NIGHTLY.2", "1.0.0-nightly.2"))
            assertTrue(VersionComparator.compareVersions("1.0.0-RC.1", "1.0.0-MILESTONE.1") > 0)
        } finally {
            Locale.setDefault(previousLocale)
        }
    }
}
