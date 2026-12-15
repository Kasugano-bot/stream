package io.github.kasuganobot.stream.core.platform

import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.model.PlatformAuthHealth
import io.github.kasuganobot.stream.core.model.PlatformAuthStatus
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlatformCookieUtilsTest {

    @Test
    fun `parseCookieHeader strips Cookie prefix newlines and Set-Cookie attributes`() {
        val raw = "Cookie: SESSDATA=abc123; Path=/; HttpOnly; Domain=.bilibili.com\r\nbili_jct=csrf456; Max-Age=15552000; Secure"
        val map = PlatformCookieUtils.parseCookieHeader(raw)
        assertEquals(mapOf("SESSDATA" to "abc123", "bili_jct" to "csrf456"), map)
        assertEquals("SESSDATA=abc123; bili_jct=csrf456", PlatformCookieUtils.encodeCookieHeader(map))
    }

    @Test
    fun `collectRedirectChainSetCookies returns chronological oldest to newest hops`() {
        val req = Request.Builder().url("https://passport.douyu.com/callback").build()
        val hop1 = Response.Builder()
            .request(req)
            .protocol(Protocol.HTTP_1_1)
            .code(302)
            .message("Found")
            .addHeader("Set-Cookie", "LTP0=long_sso_token; Domain=.douyu.com; Path=/")
            .addHeader("Set-Cookie", "acf_auth=temp_old; Domain=.douyu.com; Path=/")
            .build()
        val hop2 = Response.Builder()
            .request(req)
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .priorResponse(hop1)
            .addHeader("Set-Cookie", "acf_auth=final_new; Domain=.douyu.com; Path=/")
            .addHeader("Set-Cookie", "acf_jwt_token=jwt_final; Domain=.douyu.com; Path=/")
            .build()

        val headers = PlatformCookieUtils.collectRedirectChainSetCookies(hop2)
        val merged = LinkedHashMap<String, String>()
        assertTrue(PlatformCookieUtils.applySetCookieHeaders(merged, headers))
        assertEquals("long_sso_token", merged["LTP0"])
        assertEquals("final_new", merged["acf_auth"])
        assertEquals("jwt_final", merged["acf_jwt_token"])
    }

    @Test
    fun `applySetCookieHeaders honors deletions and respects protectedKeys`() {
        val map = LinkedHashMap(
            mapOf(
                "passToken" to "keep_me",
                "kuaishou.live.web_st" to "old_st",
                "temp_key" to "bye"
            )
        )
        val headers = listOf(
            "passToken=; Max-Age=0; Domain=.kuaishou.com; Path=/",
            "temp_key=deleted; Expires=Thu, 01-Jan-1970 00:00:01 GMT; Path=/",
            "kuaishou.live.web_st=fresh_st; HttpOnly; Path=/"
        )
        val changed = PlatformCookieUtils.applySetCookieHeaders(
            target = map,
            setCookieHeaders = headers,
            honorDeletions = true,
            protectedKeys = setOf("passToken")
        )
        assertTrue(changed)
        assertEquals("keep_me", map["passToken"])
        assertEquals("fresh_st", map["kuaishou.live.web_st"])
        assertNull(map["temp_key"])
    }

    @Test
    fun `PlatformAuthHealth displayAccountSummary and alert flag reflect status accurately`() {
        val valid = PlatformAuthHealth(
            platform = Platform.BILIBILI,
            status = PlatformAuthStatus.VALID,
            accountName = "流光测试",
            accountId = "10086"
        )
        assertEquals("流光测试 (10086)", valid.displayAccountSummary)
        assertFalse(valid.hasExpiredAlert)
        assertTrue(valid.isAuthenticatedValid)

        val expired = valid.copy(status = PlatformAuthStatus.EXPIRED)
        assertTrue(expired.hasExpiredAlert)
        assertFalse(expired.isAuthenticatedValid)
    }
}
