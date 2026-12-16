package io.github.kasuganobot.stream.core.network

import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.net.ServerSocket
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class OkHttpCoroutinesTest {
    @Test
    fun cancelsWaitingForHeaders() = verifyCancellation(afterHeaders = false)

    @Test
    fun cancelsBlockedChunkedRead() = verifyCancellation(afterHeaders = true)

    private fun verifyCancellation(afterHeaders: Boolean) = runBlocking {
        val client = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).readTimeout(10, TimeUnit.SECONDS).build()
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { listener ->
            listener.soTimeout = 5_000
            val requestReceived = CompletableDeferred<Unit>()
            val reading = CompletableDeferred<Unit>()
            val closed = async(Dispatchers.IO) {
                listener.accept().use { socket ->
                    socket.soTimeout = 5_000
                    val input = socket.getInputStream().bufferedReader()
                    while (!input.readLine().isNullOrEmpty()) { /* consume HTTP headers */ }
                    requestReceived.complete(Unit)
                    if (afterHeaders) {
                        socket.getOutputStream().apply {
                            write("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n1\r\na\r\n".toByteArray())
                            flush()
                        }
                    }
                    input.read()
                }
            }
            val call = client.newCall(Request.Builder().url("http://127.0.0.1:${listener.localPort}/").build())
            val job = launch(Dispatchers.IO) {
                call.useCancellable { response ->
                    val source = response.body.source()
                    assertTrue(source.request(1))
                    reading.complete(Unit)
                    response.body.readUtf8Limited(1024, "body")
                }
            }
            withTimeout(3_000) {
                requestReceived.await()
                if (afterHeaders) reading.await()
                assertFalse(call.isCanceled())
                job.cancelAndJoin()
                assertTrue(call.isCanceled())
                assertEquals(-1, closed.await())
            }
        }
    }

    @Test
    fun limitsDeclaredAndUndeclaredByteCountsIncludingUtf8() {
        fun chunked(text: String): ResponseBody = object : ResponseBody() {
            val buffer = Buffer().writeUtf8(text)
            override fun source() = buffer
            override fun contentLength() = -1L
            override fun contentType() = null
        }
        assertEquals("流光", chunked("流光").readUtf8Limited(6, "sample"))
        assertThrows(IOException::class.java) { chunked("流光").readUtf8Limited(5, "sample") }
        assertThrows(IOException::class.java) { "流光".toResponseBody().readUtf8Limited(5, "sample") }
    }
}
