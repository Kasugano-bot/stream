package io.github.kasuganobot.stream.core.proto

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.zip.GZIPOutputStream

class ProtoWireCodecTest {

    @Test
    fun `roundtrip varint, negative int32, strings, bytes, fixed, and nested messages`() {
        val writer = ProtoWireWriter()
        writer.writeVarintField(1, 7719369248673729280L)
        writer.writeInt32Field(2, -42)
        writer.writeBoolField(3, true)
        writer.writeStringField(7, "ack")
        writer.writeBytesField(8, byteArrayOf(1, 2, 3, 4))
        writer.writeMessageField(12) { nested ->
            nested.writeVarintField(1, 954422906607L)
            nested.writeStringField(3, "流光测试主播🌸")
            nested.writeStringField(1028, "7719369248673729280")
        }
        writer.writeTag(20, ProtoWireCodec.WIRE_FIXED32)
        writer.writeFixed32(0x12345678)
        writer.writeTag(21, ProtoWireCodec.WIRE_FIXED64)
        writer.writeFixed64(0x0102030405060708L)

        val encoded = writer.toByteArray()
        val reader = ProtoWireReader(encoded)

        var f1 = 0L
        var f2 = 0
        var f3 = false
        var f7 = ""
        var f8 = ByteArray(0)
        var nestedId = 0L
        var nestedNick = ""
        var nestedHighTag = ""

        while (reader.nextField() != 0) {
            when (reader.currentFieldNumber) {
                1 -> f1 = reader.readVarint()
                2 -> f2 = reader.readInt32()
                3 -> f3 = reader.readBool()
                7 -> f7 = reader.readString()
                8 -> f8 = reader.readBytes()
                12 -> {
                    val sub = reader.readSlice()
                    while (sub.nextField() != 0) {
                        when (sub.currentFieldNumber) {
                            1 -> nestedId = sub.readVarint()
                            3 -> nestedNick = sub.readString()
                            1028 -> nestedHighTag = sub.readString()
                            else -> sub.skipField()
                        }
                    }
                }
                // Intentionally skip fixed32 & fixed64 to verify skipField()
                else -> reader.skipField()
            }
        }

        assertFalse(reader.hasRemaining())
        assertEquals(7719369248673729280L, f1)
        assertEquals(-42, f2)
        assertTrue(f3)
        assertEquals("ack", f7)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), f8)
        assertEquals(954422906607L, nestedId)
        assertEquals("流光测试主播🌸", nestedNick)
        assertEquals("7719369248673729280", nestedHighTag)
    }

    @Test
    fun `douyin heartbeat literal matches PushFrame payloadType hb wire bytes`() {
        val hb = ProtoWireWriter().apply {
            writeStringField(7, "hb")
        }.toByteArray()
        assertArrayEquals(byteArrayOf(0x3A, 0x02, 0x68, 0x62), hb)
    }

    @Test(expected = IOException::class)
    fun `oversized length-delimited field throws IOException without OOM allocation`() {
        val malicious = ProtoWireWriter().apply {
            writeTag(1, ProtoWireCodec.WIRE_LENGTH_DELIMITED)
            writeVarint(1_500_000_000L) // claims 1.5 GB inside a 7-byte packet
            writeRawByte(0x41)
        }.toByteArray()

        val reader = ProtoWireReader(malicious)
        reader.nextField()
        reader.readBytes()
    }

    @Test
    fun `gunzipBounded decompresses valid gzip and enforces maxOutputBytes cap`() {
        val plain = "PureStream Danmaku Frame ".repeat(120).toByteArray(Charsets.UTF_8)
        val gz = ByteArrayOutputStream().also { baos ->
            GZIPOutputStream(baos).use { it.write(plain) }
        }.toByteArray()

        assertTrue(ProtoWireCodec.isGzipPayload(gz))
        assertArrayEquals(plain, ProtoWireCodec.gunzipBounded(gz, maxOutputBytes = 16 * 1024))

        var rejected = false
        try {
            ProtoWireCodec.gunzipBounded(gz, maxOutputBytes = 512)
        } catch (_: IOException) {
            rejected = true
        }
        assertTrue("Expected IOException when gzip output exceeds maxOutputBytes", rejected)
    }

    @Test(expected = IOException::class)
    fun `positive 33-bit tag varint throws IOException instead of truncating modulo 2^32`() {
        val oversizedTag = ProtoWireWriter().apply {
            writeVarint(0x1_0000_0008L) // upper 32 bits non-zero
            writeVarint(1L)
        }.toByteArray()
        ProtoWireReader(oversizedTag).nextField()
    }
}
