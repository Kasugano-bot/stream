package io.github.kasuganobot.stream.core.text

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.util.Base64

class PlatformBase64Test {
    @Test fun standardAndUrlFormsMatchTheOriginalWireFormatsWithOrWithoutPadding() {
        for (length in 0..260) {
            val input = ByteArray(length) { (it * 131 + length).toByte() }
            val standard = Base64.getEncoder().encodeToString(input)
            val url = Base64.getUrlEncoder().encodeToString(input)
            assertEquals(standard, standardBase64.encode(input))
            assertEquals(url.trimEnd('='), urlBase64.encode(input))
            assertArrayEquals(input, standardBase64.decode(standard))
            assertArrayEquals(input, standardBase64.decode(standard.trimEnd('=')))
            assertArrayEquals(input, urlBase64.decode(url))
            assertArrayEquals(input, urlBase64.decode(url.trimEnd('=')))
        }
    }

    @Test fun invalidCharactersMixedAlphabetsAndTruncatedPayloadsAreRejected() {
        for (value in listOf("a", "ab=c", "AA===", "dG VzdA==", "%%==", "AA==BA==")) {
            assertThrows(IllegalArgumentException::class.java) { val _ = standardBase64.decode(value) }
            assertThrows(IllegalArgumentException::class.java) { val _ = urlBase64.decode(value) }
        }
        assertThrows(IllegalArgumentException::class.java) { val _ = standardBase64.decode("-_8") }
        assertThrows(IllegalArgumentException::class.java) { val _ = urlBase64.decode("+/8=") }
    }
}
