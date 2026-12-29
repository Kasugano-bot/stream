package io.github.kasuganobot.stream.core.network

import java.io.File
import java.net.ProtocolException
import javax.xml.parsers.DocumentBuilderFactory
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

class Android6CleartextPolicyTest {
    private val marshmallow = OkHttpClient.Builder().applyAndroid6CleartextPolicy(23).build()

    @Test
    fun domainsAndSubdomainRulesMatchTheAndroidNetworkSecurityConfig() {
        val path = "src/main/res/xml/network_security_config.xml"
        val xml = listOf(File(path), File("app/$path")).first(File::isFile)
        val config = DocumentBuilderFactory.newInstance().apply {
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        }.newDocumentBuilder().parse(xml)
        val base = config.getElementsByTagName("base-config").item(0) as Element
        assertEquals("true", base.getAttribute("cleartextTrafficPermitted"))
        val domains = config.getElementsByTagName("domain")
        val expected = mutableSetOf<String>()
        for (index in 0 until domains.length) {
            val domain = domains.item(index) as Element
            val group = domain.parentNode as Element
            assertEquals("false", group.getAttribute("cleartextTrafficPermitted"))
            assertEquals("true", domain.getAttribute("includeSubdomains"))
            expected.add(domain.textContent.trim())
        }
        assertEquals(expected, Android6CleartextPolicy.httpsOnlyDomains)
    }

    @Test
    fun onlyAndroid6InstallsBothGuardsAndDerivedClientsInheritThem() {
        val stream = marshmallow.newBuilder().build()
        assertSame(Android6CleartextPolicy, stream.interceptors.single())
        assertSame(Android6CleartextPolicy, stream.networkInterceptors.single())
        assertTrue(stream.followRedirects && stream.followSslRedirects)
        for (sdk in listOf(24, 25, 28, 33, 37)) {
            val client = OkHttpClient.Builder().applyAndroid6CleartextPolicy(sdk).build()
            assertTrue(client.interceptors.isEmpty())
            assertTrue(client.networkInterceptors.isEmpty())
        }
    }

    @Test
    fun blocksDirectRequestsAndRedirectDestinationsBeforeWritingHttpHeaders() {
        for (domain in Android6CleartextPolicy.httpsOnlyDomains) {
            assertThrows(ProtocolException::class.java) { exchange("http://$domain/path") }
            assertThrows(ProtocolException::class.java) {
                exchange("https://example.org/start", "http://Sub.${domain.uppercase()}./next")
            }
            assertEquals(domain, exchange("https://$domain/path"))
        }
    }

    @Test
    fun keepsVideoRedirectsAndUnrelatedHostnamesWorking() {
        assertEquals("cdn.edgesrv.com", exchange("https://wup.huya.com", "http://cdn.edgesrv.com/room.flv"))
        assertEquals("192.0.2.8", exchange("https://example.org", "http://192.0.2.8:8080/a.ts"))
        assertEquals("github.com.example.org", exchange("http://github.com.example.org"))
        assertEquals("notgithub.com", exchange("http://notgithub.com/segment"))
        assertEquals("passport.bilibili.com", exchange("https://example.org", "https://passport.bilibili.com"))
    }

    // Simulate a follow-up between the two installed interceptors. A synthetic terminal response
    // keeps both the direct and redirected request paths entirely in memory.
    private fun exchange(initial: String, destination: String = initial): String {
        val client = marshmallow.newBuilder()
            .addInterceptor { chain ->
                chain.proceed(chain.request().newBuilder().url(destination).build())
            }
            .addInterceptor(marshmallow.networkInterceptors.single())
            .addInterceptor { chain ->
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                    .code(200).message("OK").body("".toResponseBody()).build()
            }
            .build()
        val request = Request.Builder().url(initial).build()
        return client.newCall(request).execute().use { it.request.url.host }
    }
}
