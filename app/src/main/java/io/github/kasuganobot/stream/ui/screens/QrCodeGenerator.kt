package io.github.kasuganobot.stream.ui.screens

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.graphics.createBitmap
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import io.github.kasuganobot.stream.core.text.standardBase64

/**
 * Pure ZXing QR Code encoder + Android [ImageBitmap] converter.
 */
object QrCodeGenerator {
    const val DATA_IMAGE_PNG_BASE64_PREFIX = "data:image/png;base64,"
    private const val BLACK_ARGB = 0xFF000000.toInt()
    private const val WHITE_ARGB = 0xFFFFFFFF.toInt()

    fun isBase64PngDataUri(content: String): Boolean =
        content.trim().startsWith(DATA_IMAGE_PNG_BASE64_PREFIX, ignoreCase = true)

    /**
     * Decodes a `"data:image/png;base64,..."` URI into verified raw PNG bytes (`\x89PNG` header).
     * Pure JVM-compatible for fast unit testing.
     */
    fun decodeBase64PngDataUri(content: String): ByteArray {
        val trimmed = content.trim()
        require(isBase64PngDataUri(trimmed)) {
            "Expected data:image/png;base64, prefix"
        }
        val rawBase64 = trimmed.substring(DATA_IMAGE_PNG_BASE64_PREFIX.length)
            .filterNot { it.isWhitespace() }
        require(rawBase64.isNotEmpty()) { "Empty base64 PNG payload" }
        val bytes = standardBase64.decode(rawBase64)
        require(
            bytes.size >= 4 &&
                bytes[0] == 0x89.toByte() &&
                bytes[1] == 0x50.toByte() &&
                bytes[2] == 0x4E.toByte() &&
                bytes[3] == 0x47.toByte()
        ) {
            "Decoded QR payload does not carry a valid PNG header"
        }
        return bytes
    }

    /**
     * Generates a square ARGB_8888 pixel array from [content] using [QRCodeWriter].
     * Pure JVM-compatible for fast unit testing.
     */
    fun encodeQrArgbPixels(content: String, sizePx: Int = 512): IntArray {
        require(content.isNotBlank()) { "QR content must not be blank" }
        require(sizePx >= 64) { "QR sizePx must be >= 64" }

        val hints = mapOf(
            EncodeHintType.CHARACTER_SET to "UTF-8",
            EncodeHintType.MARGIN to 1
        )
        val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, sizePx, sizePx, hints)
        val w = matrix.width
        val h = matrix.height
        val pixels = IntArray(w * h)
        for (y in 0 until h) {
            val rowOffset = y * w
            for (x in 0 until w) {
                pixels[rowOffset + x] = if (matrix.get(x, y)) BLACK_ARGB else WHITE_ARGB
            }
        }
        return pixels
    }

    fun generateQrImageBitmap(content: String, sizePx: Int = 256): ImageBitmap {
        val pixels = encodeQrArgbPixels(content, sizePx)
        val bitmap = createBitmap(sizePx, sizePx, Bitmap.Config.RGB_565)
        bitmap.setPixels(pixels, 0, sizePx, 0, 0, sizePx, sizePx)
        return bitmap.asImageBitmap()
    }

    /**
     * Renders either an official server-issued `"data:image/png;base64,..."` PNG QR image (Huya / Douyin / Kuaishou)
     * or a ZXing-encoded QR matrix for URL strings (Bilibili / Douyu / Kuaishou).
     */
    fun resolveQrImageBitmap(qrContentUrl: String, sizePx: Int = 256): ImageBitmap {
        if (isBase64PngDataUri(qrContentUrl)) {
            val pngBytes = decodeBase64PngDataUri(qrContentUrl)
            val opts = BitmapFactory.Options().apply {
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            val decoded = BitmapFactory.decodeByteArray(pngBytes, 0, pngBytes.size, opts)
                ?: throw IllegalArgumentException("Unable to decode base64 PNG QR bitmap")
            return decoded.asImageBitmap()
        }
        return generateQrImageBitmap(qrContentUrl, sizePx = sizePx)
    }
}
