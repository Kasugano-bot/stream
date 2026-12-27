package io.github.kasuganobot.stream.di

import io.github.kasuganobot.stream.core.model.Platform
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LineExpiryTest {
    @Test
    fun lineSwitchReadsFutureTimestampsWithoutReusingOldLineLifetime() {
        val now = 1_800_000_000L
        val prior = now + 90L
        val url = "https://live.example/test.flv?"
        for (platform in listOf(Platform.DOUYIN, Platform.KUAISHOU)) {
            for (query in listOf("expire=1800003600000", "wsTime=1800000000&expire=1800003600",
                "wsTime=1800000000&expires=1800003600000#live", "txTime=" + (now + 3600).toString(16))) {
                assertEquals(query, now + 3600, lineExpiryEpochSec(platform, url + query, prior, now))
            }
            assertNull(lineExpiryEpochSec(platform, url + "wsTime=1800000000", prior, now))
        }
        assertEquals(now + 3600, lineExpiryEpochSec(Platform.KUAISHOU, url + "wsTime=1800000000&auth_key=1800003600-test", prior, now))
        assertEquals(prior, lineExpiryEpochSec(Platform.BILIBILI, url + "t=1800003600", prior, now))
    }
}
