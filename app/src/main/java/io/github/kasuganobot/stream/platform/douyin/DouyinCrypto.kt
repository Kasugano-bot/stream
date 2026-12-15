package io.github.kasuganobot.stream.platform.douyin

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import kotlin.random.Random

/**
 * Pure-Kotlin cryptographic signers and token generators for Douyin Live (zero JS engine, zero reflection):
 * 1. [DOUYIN_USER_AGENT]: Unified desktop Edge User-Agent (must match [signAbogusV2] input byte-for-byte).
 * 2. [sm3]: Standard GB/T 32905-2016 256-bit SM3 digest.
 * 3. [signAbogusV2]: Pure `bdms.js v1.0.1.19-fix.01` (`salt = "dhzx"`) `a_bogus` v2 signer with host profiles.
 * 4. [generateWsSignature]: Pure 40-line `frontierSign` (`X-MS-STUB` double-MD5 + 1-byte RC4 + custom Base64)
 *    for WebSocket Danmaku & `/webcast/im/fetch/`.
 * 5. [generateAcSignature]: Pure `__ac_nonce` -> `__ac_signature` (`_02B4Z6wo00f01...`) solver for `www.douyin.com`.
 * 6. [generateMsToken], [generateVerifyFp], [generateUserUniqueId], and RFC-3986 [percentEncode].
 */
object DouyinCrypto {

    const val DOUYIN_USER_AGENT: String =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/125.0.0.0 Safari/537.36 Edg/125.0.0.0"

    private const val ABOGUS_SALT = "dhzx"
    private const val ABOGUS_B64_S3 = "ckdp1h4ZKsUB80/Mfvw36XIgR25+WQAlEi7NLboqYTOPuzmFjJnryx9HVGDaStCe"
    private const val ABOGUS_B64_S4 = "Dkdpgh2ZmsQB80/MfvV36XI1R45-WUAlEixNLwoqYTOPuzKFjJnry79HbGcaStCe"
    private const val WS_XBOGUS_B64 = "Dkdpgh4ZKsQB80/Mfvw36XI1R25+WUAlEi7NLboqYTOPuzmFjJnryx9HVGcaStCe"

    private const val MS_TOKEN_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
    private const val BASE36_ALPHABET = "0123456789abcdefghijklmnopqrstuvwxyz"
    private const val BASE62_ALPHABET = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz"
    private const val HEX_UPPER = "0123456789ABCDEF"

    private const val DEFAULT_BROWSER_INFO = "1536|742|1536|864|1536|864|1536|864|Win32"
    private const val FORTNIGHT_EPOCH_BASE_MS = 1_721_836_800_000L
    private const val FORTNIGHT_DURATION_MS = 14L * 24L * 60L * 60L * 1_000L

    private val ABOGUS_CHECK_FIELDS = intArrayOf(
        24, 26, 27, 28, 29, 30, 31, 32, 33, 34,
        35, 36, 38, 39, 40, 41, 42, 43, 44, 45,
        46, 47, 48, 49, 51, 52, 53, 55, 56, 57,
        59, 60, 61, 62, 63, 64, 65, 66, 67, 68,
        69, 70, 71, 72, 73, 74, 79, 80, 84, 85
    )

    private val ABOGUS_FIELD_ORDER = intArrayOf(
        34, 44, 56, 61, 73, 29, 70, 45, 35, 49,
        38, 66, 51, 68, 28, 48, 64, 47, 30, 71,
        26, 55, 31, 69, 59, 40, 62, 63, 27, 72,
        41, 74, 57, 52, 42, 39, 33, 67, 53, 43,
        65, 46, 36, 24, 60, 32, 79, 80, 84, 85
    )

    private val secureRandom = SecureRandom()

    enum class AbogusHostProfile(
        val aid: Int,
        val pageId: Int,
        val minor: Int,
        val flag0: Int,
        val flag1: Int,
        val flag2: Int,
        val nrFlags: Int
    ) {
        /** Default profile for `live.douyin.com` and `login.douyin.com` Passport APIs. */
        LIVE_DEFAULT(
            aid = 6383,
            pageId = 6241,
            minor = 14,
            flag0 = 0,
            flag1 = 0,
            flag2 = 0,
            nrFlags = 0x21
        ),

        /** Profile for `www.douyin.com` live search (`/aweme/v1/web/live/search/`). */
        WWW_SEARCH(
            aid = 6383,
            pageId = 11881,
            minor = 8,
            flag0 = 132,
            flag1 = 1,
            flag2 = 1,
            nrFlags = 0x01
        );

        companion object {
            fun forHost(host: String): AbogusHostProfile = when (host.trim().lowercase(Locale.US)) {
                "www.douyin.com" -> WWW_SEARCH
                else -> LIVE_DEFAULT
            }
        }
    }

    // =========================================================================
    // 1. Standard SM3 (GB/T 32905-2016) 256-bit Digest
    // =========================================================================

    fun sm3(bytes: ByteArray): ByteArray {
        val bitLen = bytes.size.toLong() * 8L
        val rem = (bytes.size + 1) % 64
        val zeroPad = if (rem <= 56) 56 - rem else 120 - rem
        val totalLen = bytes.size + 1 + zeroPad + 8
        val msg = ByteArray(totalLen)
        System.arraycopy(bytes, 0, msg, 0, bytes.size)
        msg[bytes.size] = 0x80.toByte()

        val lenOffset = totalLen - 8
        for (i in 0 until 8) {
            msg[lenOffset + i] = ((bitLen ushr ((7 - i) * 8)) and 0xFFL).toByte()
        }

        var v0 = 0x7380166F
        var v1 = 0x4914B2B9
        var v2 = 0x172442D7
        var v3 = 0xDA8A0600.toInt()
        var v4 = 0xA96F30BC.toInt()
        var v5 = 0x163138AA
        var v6 = 0xE38DEE4D.toInt()
        var v7 = 0xB0FB0E4E.toInt()

        val w = IntArray(68)
        var offset = 0
        while (offset < totalLen) {
            for (i in 0 until 16) {
                val base = offset + i * 4
                w[i] = ((msg[base].toInt() and 0xFF) shl 24) or
                    ((msg[base + 1].toInt() and 0xFF) shl 16) or
                    ((msg[base + 2].toInt() and 0xFF) shl 8) or
                    (msg[base + 3].toInt() and 0xFF)
            }
            for (j in 16 until 68) {
                val x = w[j - 16] xor w[j - 9] xor Integer.rotateLeft(w[j - 3], 15)
                val p1 = x xor Integer.rotateLeft(x, 15) xor Integer.rotateLeft(x, 23)
                w[j] = p1 xor Integer.rotateLeft(w[j - 13], 7) xor w[j - 6]
            }

            var a = v0
            var b = v1
            var c = v2
            var d = v3
            var e = v4
            var f = v5
            var g = v6
            var h = v7

            for (j in 0 until 64) {
                val tj = if (j < 16) 0x79CC4519 else 0x7A879D8A
                val aRot12 = Integer.rotateLeft(a, 12)
                val ss1 = Integer.rotateLeft(aRot12 + e + Integer.rotateLeft(tj, j), 7)
                val ss2 = ss1 xor aRot12
                val ff = if (j < 16) {
                    a xor b xor c
                } else {
                    (a and b) or (a and c) or (b and c)
                }
                val gg = if (j < 16) {
                    e xor f xor g
                } else {
                    (e and f) or (e.inv() and g)
                }
                val w1j = w[j] xor w[j + 4]
                val tt1 = ff + d + ss2 + w1j
                val tt2 = gg + h + ss1 + w[j]
                d = c
                c = Integer.rotateLeft(b, 9)
                b = a
                a = tt1
                h = g
                g = Integer.rotateLeft(f, 19)
                f = e
                e = tt2 xor Integer.rotateLeft(tt2, 9) xor Integer.rotateLeft(tt2, 17)
            }

            v0 = v0 xor a
            v1 = v1 xor b
            v2 = v2 xor c
            v3 = v3 xor d
            v4 = v4 xor e
            v5 = v5 xor f
            v6 = v6 xor g
            v7 = v7 xor h

            offset += 64
        }

        val out = ByteArray(32)
        writeBigEndianInt(out, 0, v0)
        writeBigEndianInt(out, 4, v1)
        writeBigEndianInt(out, 8, v2)
        writeBigEndianInt(out, 12, v3)
        writeBigEndianInt(out, 16, v4)
        writeBigEndianInt(out, 20, v5)
        writeBigEndianInt(out, 24, v6)
        writeBigEndianInt(out, 28, v7)
        return out
    }

    fun sm3Hex(bytes: ByteArray): String = bytesToLowerHex(sm3(bytes))

    private fun writeBigEndianInt(dst: ByteArray, offset: Int, value: Int) {
        dst[offset] = ((value ushr 24) and 0xFF).toByte()
        dst[offset + 1] = ((value ushr 16) and 0xFF).toByte()
        dst[offset + 2] = ((value ushr 8) and 0xFF).toByte()
        dst[offset + 3] = (value and 0xFF).toByte()
    }

    // =========================================================================
    // 2. ABogusV2 (bdms.js v1.0.1.19-fix.01, salt = "dhzx")
    // =========================================================================

    /**
     * BDMS descending-S-box multiplicative RC4 (`box[255 - i] = i`).
     */
    internal fun bdmsRc4(key: ByteArray, data: ByteArray): ByteArray {
        require(key.isNotEmpty()) { "bdmsRc4 key must not be empty" }
        val box = IntArray(256) { 255 - it }
        var j = 0
        for (i in 0 until 256) {
            val k = key[i % key.size].toInt() and 0xFF
            j = (j * box[i] + j + k) and 0xFF
            val tmp = box[i]
            box[i] = box[j]
            box[j] = tmp
        }

        val out = ByteArray(data.size)
        var i = 0
        j = 0
        for (idx in data.indices) {
            i = (i + 1) and 0xFF
            j = (j + box[i]) and 0xFF
            val tmp = box[i]
            box[i] = box[j]
            box[j] = tmp
            val ks = box[(box[i] + box[j]) and 0xFF]
            out[idx] = ((data[idx].toInt() and 0xFF) xor ks).toByte()
        }
        return out
    }

    /**
     * Standard ascending-S-box RC4 (`s[i] = i`).
     */
    internal fun stdRc4(data: ByteArray, key: ByteArray): ByteArray {
        require(key.isNotEmpty()) { "stdRc4 key must not be empty" }
        val s = IntArray(256) { it }
        var j = 0
        for (i in 0 until 256) {
            j = (j + s[i] + (key[i % key.size].toInt() and 0xFF)) and 0xFF
            val tmp = s[i]
            s[i] = s[j]
            s[j] = tmp
        }

        val out = ByteArray(data.size)
        var i = 0
        j = 0
        for (idx in data.indices) {
            i = (i + 1) and 0xFF
            j = (j + s[i]) and 0xFF
            val tmp = s[i]
            s[i] = s[j]
            s[j] = tmp
            out[idx] = ((data[idx].toInt() and 0xFF) xor s[(s[i] + s[j]) and 0xFF]).toByte()
        }
        return out
    }

    internal fun encodeCustomBase64Padded(data: ByteArray, alphabet: String): String {
        if (data.isEmpty()) return ""
        val sb = StringBuilder(((data.size + 2) / 3) * 4)
        var offset = 0
        while (offset < data.size) {
            val rem = minOf(3, data.size - offset)
            val b0 = data[offset].toInt() and 0xFF
            val b1 = if (rem > 1) data[offset + 1].toInt() and 0xFF else 0
            val b2 = if (rem > 2) data[offset + 2].toInt() and 0xFF else 0
            val block = (b0 shl 16) or (b1 shl 8) or b2

            sb.append(alphabet[(block ushr 18) and 0x3F])
            sb.append(alphabet[(block ushr 12) and 0x3F])
            if (rem > 1) sb.append(alphabet[(block ushr 6) and 0x3F])
            if (rem > 2) sb.append(alphabet[block and 0x3F])

            offset += 3
        }
        val padCount = (4 - (sb.length % 4)) % 4
        repeat(padCount) { sb.append('=') }
        return sb.toString()
    }

    /**
     * Generates the raw `a_bogus` v2 token (`bdms.js v1.0.1.19-fix.01`, `salt = "dhzx"`).
     *
     * Note: [encodedQuery] and [encodedBody] must be the exact wire-encoded query/body strings
     * (prior to appending `&a_bogus=...`). Percent-encode the returned token with [percentEncode]
     * when appending to URL query strings.
     */
    fun signAbogusV2(
        encodedQuery: String,
        encodedBody: String = "",
        userAgent: String = DOUYIN_USER_AGENT,
        profile: AbogusHostProfile = AbogusHostProfile.LIVE_DEFAULT,
        nowMs: Long = System.currentTimeMillis(),
        random: Random = Random.Default
    ): String {
        val ink = nowMs - 1L
        val fortnights = ((nowMs - FORTNIGHT_EPOCH_BASE_MS).floorDiv(FORTNIGHT_DURATION_MS)).toInt() and 0xFF
        val infoBytes = DEFAULT_BROWSER_INFO.toByteArray(Charsets.US_ASCII)
        val tailBytes = "${(nowMs + 3L) and 0xFFL},".toByteArray(Charsets.US_ASCII)

        // Second SM3 hashes the raw 32 bytes of the first SM3 digest
        val h1 = sm3(sm3((encodedQuery + ABOGUS_SALT).toByteArray(Charsets.UTF_8)))
        val h2 = sm3(sm3((encodedBody + ABOGUS_SALT).toByteArray(Charsets.UTF_8)))

        val uaBytes = userAgent.trim().toByteArray(Charsets.ISO_8859_1)
        val uaSealed = bdmsRc4(
            key = byteArrayOf(0, 1, (profile.minor and 0xFF).toByte()),
            data = uaBytes
        )
        val hUa = sm3(encodeCustomBase64Padded(uaSealed, ABOGUS_B64_S3).toByteArray(Charsets.UTF_8))

        val fields = IntArray(86)
        fields[24] = 41
        fields[26] = fortnights
        fields[27] = 6
        fields[28] = 3
        fields[35] = 1
        fields[36] = 0
        fields[38] = profile.nrFlags and 0xFF
        fields[39] = 0
        fields[40] = profile.flag0 and 0xFF
        fields[41] = profile.flag1 and 0xFF
        fields[42] = profile.flag2 and 0xFF
        fields[43] = 0
        fields[66] = 3
        fields[79] = infoBytes.size and 0xFF
        fields[80] = (infoBytes.size ushr 8) and 0xFF
        fields[84] = tailBytes.size and 0xFF
        fields[85] = (tailBytes.size ushr 8) and 0xFF

        writeLittleEndianBytes(fields, startIdx = 29, value = nowMs, count = 6)
        writeLittleEndianBytes(fields, startIdx = 44, value = profile.minor.toLong(), count = 4)
        writeLittleEndianBytes(fields, startIdx = 60, value = ink, count = 6)
        writeLittleEndianBytes(fields, startIdx = 67, value = profile.pageId.toLong(), count = 4)
        writeLittleEndianBytes(fields, startIdx = 71, value = profile.aid.toLong(), count = 4)

        fields[48] = h1[9].toInt() and 0xFF
        fields[49] = h1[18].toInt() and 0xFF
        fields[51] = escapeCanary(h1, startIdx = 3, sentinel = 11, fallback = 12)

        fields[52] = h2[10].toInt() and 0xFF
        fields[53] = h2[19].toInt() and 0xFF
        fields[55] = escapeCanary(h2, startIdx = 4, sentinel = 8, fallback = 9)

        fields[56] = hUa[11].toInt() and 0xFF
        fields[57] = hUa[21].toInt() and 0xFF
        fields[59] = escapeCanary(hUa, startIdx = 5, sentinel = 12, fallback = 13)

        val v6 = random.nextInt(65536)
        val r = random.nextInt(240)
        val probeNoise = if (r > 109) r + (r % 2) + 1 else r
        val tripNoise = (random.nextInt(256) and 0x4D) or 0xB2

        val version = IntArray(8)
        blendPairInto(version, 0, c0 = 1, c1 = 0, r0 = v6 and 0xFF, r1 = (v6 ushr 8) and 0xFF)
        blendPairInto(version, 4, c0 = 1, c1 = 0, r0 = probeNoise, r1 = tripNoise)

        var checksum = 0
        for (vByte in version) {
            checksum = checksum xor (vByte and 0xFF)
        }
        for (fid in ABOGUS_CHECK_FIELDS) {
            checksum = checksum xor (fields[fid] and 0xFF)
        }

        val payload = ByteArray(ABOGUS_FIELD_ORDER.size + infoBytes.size + tailBytes.size + 1)
        var pPos = 0
        for (fid in ABOGUS_FIELD_ORDER) {
            payload[pPos++] = (fields[fid] and 0xFF).toByte()
        }
        System.arraycopy(infoBytes, 0, payload, pPos, infoBytes.size)
        pPos += infoBytes.size
        System.arraycopy(tailBytes, 0, payload, pPos, tailBytes.size)
        pPos += tailBytes.size
        payload[pPos] = (checksum and 0xFF).toByte()

        // Expand 3-byte chunks -> 4 bytes with noise masks (0x91, 0x42, 0x2C)
        val fullTriples = payload.size / 3
        val remBytes = payload.size % 3
        val maxExpandedSize = fullTriples * 4 + remBytes
        val expandedTmp = ByteArray(maxExpandedSize)
        var ePos = 0
        var off = 0
        while (off < payload.size) {
            val left = payload.size - off
            if (left >= 3) {
                val g0 = payload[off].toInt() and 0xFF
                val g1 = payload[off + 1].toInt() and 0xFF
                val g2 = payload[off + 2].toInt() and 0xFF
                val nz = random.nextInt(256)
                expandedTmp[ePos++] = ((nz and 0x91) or (g0 and 0x6E)).toByte()
                expandedTmp[ePos++] = ((nz and 0x42) or (g1 and 0xBD)).toByte()
                expandedTmp[ePos++] = ((nz and 0x2C) or (g2 and 0xD3)).toByte()
                expandedTmp[ePos++] = ((g0 and 0x91) or (g1 and 0x42) or (g2 and 0x2C)).toByte()
                off += 3
            } else {
                expandedTmp[ePos++] = payload[off]
                if (left > 1 && (payload[off + 1].toInt() and 0xFF) != 0) {
                    expandedTmp[ePos++] = payload[off + 1]
                }
                break
            }
        }

        val versionAndExpanded = ByteArray(8 + ePos)
        for (i in 0 until 8) {
            versionAndExpanded[i] = (version[i] and 0xFF).toByte()
        }
        System.arraycopy(expandedTmp, 0, versionAndExpanded, 8, ePos)

        val uaLower = userAgent.lowercase(Locale.US)
        val uaBand = when {
            "edg" in uaLower -> 125
            "huawei" in uaLower -> 170
            "firefox" in uaLower -> 40
            "chrome" in uaLower -> 0
            "safari" in uaLower -> 81
            else -> 210
        }
        val hdrInts = IntArray(4)
        blendPairInto(
            hdrInts,
            0,
            c0 = 3,
            c1 = 82,
            r0 = random.nextInt(256),
            r1 = (uaBand + random.nextInt(40)) and 0xFF
        )

        val sealed = bdmsRc4(byteArrayOf(0xD3.toByte()), versionAndExpanded)
        val finalBytes = ByteArray(4 + sealed.size)
        for (i in 0 until 4) {
            finalBytes[i] = (hdrInts[i] and 0xFF).toByte()
        }
        System.arraycopy(sealed, 0, finalBytes, 4, sealed.size)
        return encodeCustomBase64Padded(finalBytes, ABOGUS_B64_S4)
    }

    fun signAbogusV2ForHost(
        encodedQuery: String,
        host: String,
        encodedBody: String = "",
        userAgent: String = DOUYIN_USER_AGENT,
        nowMs: Long = System.currentTimeMillis()
    ): String = signAbogusV2(
        encodedQuery = encodedQuery,
        encodedBody = encodedBody,
        userAgent = userAgent,
        profile = AbogusHostProfile.forHost(host),
        nowMs = nowMs
    )

    private fun escapeCanary(digest: ByteArray, startIdx: Int, sentinel: Int, fallback: Int): Int {
        for (idx in startIdx until digest.size) {
            val b = digest[idx].toInt() and 0xFF
            if (b != sentinel) return b
        }
        return fallback
    }

    private fun writeLittleEndianBytes(fields: IntArray, startIdx: Int, value: Long, count: Int) {
        for (i in 0 until count) {
            fields[startIdx + i] = ((value ushr (8 * i)) and 0xFFL).toInt()
        }
    }

    private fun blendPairInto(dst: IntArray, offset: Int, c0: Int, c1: Int, r0: Int, r1: Int) {
        val lo = r0 and 0xFF
        val hi = r1 and 0xFF
        dst[offset] = (lo and 0xAA) or (c0 and 0x55)
        dst[offset + 1] = (lo and 0x55) or (c0 and 0xAA)
        dst[offset + 2] = (hi and 0xAA) or (c1 and 0x55)
        dst[offset + 3] = (hi and 0x55) or (c1 and 0xAA)
    }

    // =========================================================================
    // 3. Pure 40-Line WebSocket Signature (frontierSign / X-MS-STUB -> 16 chars)
    // =========================================================================

    fun generateWsSignature(
        realRoomId: String,
        userUniqueId: String,
        versionCode: String = "180800",
        webcastSdkVersion: String = "1.0.15",
        counter: Int = 1,
        random: Random = Random.Default
    ): String {
        val tpl = buildString(220) {
            append("live_id=1,aid=6383,version_code=").append(versionCode)
            append(",webcast_sdk_version=").append(webcastSdkVersion)
            append(",room_id=").append(realRoomId)
            append(",sub_room_id=,sub_channel_id=,did_rule=3,user_unique_id=").append(userUniqueId)
            append(",device_platform=web,device_type=,ac=,identity=audience")
        }

        // 1. X-MS-STUB = raw 16 bytes of MD5(tpl); 2. MD5 over those 16 raw bytes -> last 2 bytes
        val stubRaw16 = MessageDigest.getInstance("MD5").digest(tpl.toByteArray(Charsets.UTF_8))
        val md5Second = MessageDigest.getInstance("MD5").digest(stubRaw16)

        val rand1 = random.nextInt(256)
        val rand2 = (random.nextInt(256) * 255) / 256
        val header = 0x40 or (rand1 and 0x1F)

        val payload = ByteArray(10)
        payload[0] = (counter and 0x3F).toByte()
        payload[1] = 0x00
        payload[2] = 0x01
        payload[3] = 0x0E
        payload[4] = 0x45
        payload[5] = 0x3F
        payload[6] = md5Second[14]
        payload[7] = md5Second[15]
        payload[8] = rand2.toByte()

        var xorVal = 0
        for (i in 0 until 9) {
            xorVal = xorVal xor (payload[i].toInt() and 0xFF)
        }
        payload[9] = xorVal.toByte()

        val encrypted10 = stdRc4(payload, byteArrayOf(rand2.toByte()))
        val final12 = ByteArray(12)
        final12[0] = header.toByte()
        final12[1] = rand2.toByte()
        System.arraycopy(encrypted10, 0, final12, 2, 10)

        val out = CharArray(16)
        var outPos = 0
        var off = 0
        while (off < 12) {
            val b0 = final12[off].toInt() and 0xFF
            val b1 = final12[off + 1].toInt() and 0xFF
            val b2 = final12[off + 2].toInt() and 0xFF
            out[outPos++] = WS_XBOGUS_B64[(b0 ushr 2) and 0x3F]
            out[outPos++] = WS_XBOGUS_B64[((b0 shl 4) or (b1 ushr 4)) and 0x3F]
            out[outPos++] = WS_XBOGUS_B64[((b1 shl 2) or (b2 ushr 6)) and 0x3F]
            out[outPos++] = WS_XBOGUS_B64[b2 and 0x3F]
            off += 3
        }
        return String(out)
    }

    // =========================================================================
    // 4. Pure __ac_signature (__ac_nonce -> _02B4Z6wo00f01...)
    // =========================================================================

    fun generateAcSignature(
        siteHost: String,
        acNonce: String,
        ua: String = DOUYIN_USER_AGENT,
        epochSec: Long = System.currentTimeMillis() / 1000L
    ): String {
        fun h1(s: String, iv: Long): Long {
            var k = iv and 0xFFFF_FFFFL
            for (ch in s) {
                k = ((k xor ch.code.toLong()) * 65599L) and 0xFFFF_FFFFL
            }
            return k
        }

        fun h3(s: String, iv: Long): Long {
            var k = iv and 0xFFFF_FFFFL
            for (ch in s) {
                k = (k * 65599L + ch.code.toLong()) and 0xFFFF_FFFFL
            }
            return k
        }

        fun encChr(v: Int): Char = when {
            v < 26 -> (v + 65).toChar()
            v < 52 -> (v + 71).toChar()
            v < 62 -> (v - 4).toChar()
            else -> (v - 17).toChar()
        }

        fun enc5(num: Long): String {
            val chars = CharArray(5)
            var idx = 0
            var shift = 24
            while (shift >= 0) {
                chars[idx++] = encChr(((num ushr shift) and 63L).toInt())
                shift -= 6
            }
            return String(chars)
        }

        val ts = epochSec and 0xFFFF_FFFFL
        val a = h1(siteHost, h1(epochSec.toString(), 0L)) % 65521L
        val low32 = (ts xor (a * 65521L)) and 0xFFFF_FFFFL
        // "10000000110000" (14 bits = 0x2030) concatenated with 32-bit low32 -> 46-bit positive integer
        val b = (0x2030L shl 32) or low32
        val c = h1(b.toString(), 0L)

        val d = enc5(b ushr 2)
        val e = (b ushr 32) and 0xFFFF_FFFFL
        val f = enc5((b shl 28) or (e ushr 4))
        val g = 582085784L xor b
        val h = enc5((e shl 26) or (g ushr 6))
        val i = encChr((g and 63L).toInt())

        val j = ((h1(ua, c) % 65521L) shl 16) or (h1(acNonce, c) % 65521L)
        val k = enc5(j ushr 2)
        val l = enc5((j shl 28) or ((524576L xor b) ushr 4))
        val m = enc5(a)

        val n = "_02B4Z6wo00f01$d$f$h$i$k$l$m"
        val o = String.format(Locale.US, "%02x", h3(n, 0L) and 0xFFL)
        return n + o
    }

    // =========================================================================
    // 5. Token, Fingerprint & URL Encoding Helpers
    // =========================================================================

    fun generateMsToken(length: Int = 184): String {
        val targetLen = length.coerceAtLeast(16)
        val chars = CharArray(targetLen)
        for (i in 0 until targetLen) {
            chars[i] = MS_TOKEN_ALPHABET[secureRandom.nextInt(MS_TOKEN_ALPHABET.length)]
        }
        return String(chars)
    }

    fun generateVerifyFp(nowMs: Long = System.currentTimeMillis()): String {
        var n = nowMs.coerceAtLeast(1L)
        val b36Builder = StringBuilder(12)
        while (n > 0L) {
            b36Builder.append(BASE36_ALPHABET[(n % 36L).toInt()])
            n /= 36L
        }
        val b36 = b36Builder.reverse().toString()

        val uuidChars = CharArray(36)
        for (i in 0 until 36) {
            uuidChars[i] = when (i) {
                8, 13, 18, 23 -> '_'
                14 -> '4'
                19 -> {
                    val r = secureRandom.nextInt(62)
                    BASE62_ALPHABET[(3 and r) or 8]
                }
                else -> BASE62_ALPHABET[secureRandom.nextInt(62)]
            }
        }
        return "verify_${b36}_${String(uuidChars)}"
    }

    /**
     * Random 19-digit anonymous `user_unique_id` in `[7300000000000000000L, 7999999999999999999L]`.
     */
    fun generateUserUniqueId(): String {
        val offset = (secureRandom.nextLong() and Long.MAX_VALUE) % 700_000_000_000_000_000L
        return (7_300_000_000_000_000_000L + offset).toString()
    }

    fun generateRandomHex(length: Int): String {
        if (length <= 0) return ""
        val bytes = ByteArray((length + 1) / 2)
        secureRandom.nextBytes(bytes)
        return bytesToLowerHex(bytes).substring(0, length)
    }

    fun bytesToLowerHex(bytes: ByteArray): String {
        val out = CharArray(bytes.size * 2)
        val hex = BASE36_ALPHABET // first 16 chars are 0..9a..f
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            out[i * 2] = hex[v ushr 4]
            out[i * 2 + 1] = hex[v and 0x0F]
        }
        return String(out)
    }

    /**
     * Strict RFC 3986 percent-encoder matching Python `urllib.parse.quote(value, safe="")`:
     * leaves `[A-Za-z0-9_.-~]` unencoded and encodes all other UTF-8 bytes as `%XX`.
     */
    fun percentEncode(value: String): String {
        if (value.isEmpty()) return ""
        val utf8 = value.toByteArray(Charsets.UTF_8)
        val sb = StringBuilder(utf8.size + 16)
        for (b in utf8) {
            val c = b.toInt() and 0xFF
            val isUnreserved = (c in 'A'.code..'Z'.code) ||
                (c in 'a'.code..'z'.code) ||
                (c in '0'.code..'9'.code) ||
                c == '_'.code ||
                c == '.'.code ||
                c == '-'.code ||
                c == '~'.code
            if (isUnreserved) {
                sb.append(c.toChar())
            } else {
                sb.append('%')
                sb.append(HEX_UPPER[(c ushr 4) and 0x0F])
                sb.append(HEX_UPPER[c and 0x0F])
            }
        }
        return sb.toString()
    }

    /**
     * Encodes an ordered map of parameters into a `k1=v1&k2=v2` query/form string using [percentEncode].
     */
    fun encodeQueryParams(params: Map<String, String>): String {
        if (params.isEmpty()) return ""
        val sb = StringBuilder(params.size * 32)
        var first = true
        for ((k, v) in params) {
            if (!first) sb.append('&')
            first = false
            sb.append(percentEncode(k)).append('=').append(percentEncode(v))
        }
        return sb.toString()
    }

    /**
     * Builds a signed URL `https://<host><path>?<encodedQuery>&a_bogus=<encodedAbogus>`
     * where `ABogusV2` signs the exact wire `encodedQuery` string.
     */
    fun buildSignedUrl(
        baseUrl: String,
        params: Map<String, String>,
        profile: AbogusHostProfile = AbogusHostProfile.LIVE_DEFAULT,
        encodedBody: String = "",
        userAgent: String = DOUYIN_USER_AGENT,
        nowMs: Long = System.currentTimeMillis()
    ): String {
        val encodedQuery = encodeQueryParams(params)
        val abogus = signAbogusV2(
            encodedQuery = encodedQuery,
            encodedBody = encodedBody,
            userAgent = userAgent,
            profile = profile,
            nowMs = nowMs
        )
        return "$baseUrl?$encodedQuery&a_bogus=${percentEncode(abogus)}"
    }
}
