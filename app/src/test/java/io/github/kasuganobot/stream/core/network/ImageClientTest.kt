package io.github.kasuganobot.stream.core.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ImageClientTest {
    @Test
    fun coversHaveTheirOwnQueueAndDeadlineWithoutChangingPlaybackOrTls() {
        val api = NetworkClientFactory.apiClient
        val images = NetworkClientFactory.imageClient
        assertNotSame(api.dispatcher, images.dispatcher)
        assertNotSame(api.connectionPool, images.connectionPool)
        assertEquals(6, images.dispatcher.maxRequests)
        assertEquals(3, images.dispatcher.maxRequestsPerHost)
        assertEquals(8_000, images.callTimeoutMillis)
        assertEquals(4_000, images.connectTimeoutMillis)
        assertEquals(5_000, images.readTimeoutMillis)
        assertSame(api.sslSocketFactory, images.sslSocketFactory)
        assertEquals(api.interceptors, images.interceptors)
        assertTrue(images.interceptors.any { it is IllegalTlsHostnameInterceptor })
        assertEquals(16, api.dispatcher.maxRequests)
        assertEquals(0, api.callTimeoutMillis)
        assertEquals(0, NetworkClientFactory.flvStreamClient.callTimeoutMillis)
    }
}
