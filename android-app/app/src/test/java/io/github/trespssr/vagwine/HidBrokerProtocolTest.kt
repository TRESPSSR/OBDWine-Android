package io.github.trespssr.vagwine

import io.github.trespssr.vagwine.usb.HidBrokerProtocol
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HidBrokerProtocolTest {
    @Test
    fun encodesStandardHidrawIoctlNumbers() {
        assertEquals(0x80044801.toInt(), HidBrokerProtocol.HIDIOCGRDESCSIZE)
        assertEquals(0x80084803.toInt(), HidBrokerProtocol.HIDIOCGRAWINFO)
        val rawName64 = HidBrokerProtocol.hidIocGRawName(64)
        assertEquals('H', HidBrokerProtocol.decodeIocType(rawName64))
        assertEquals(0x04, HidBrokerProtocol.decodeIocNr(rawName64))
        assertEquals(64, HidBrokerProtocol.decodeIocSize(rawName64))
    }

    @Test
    fun marshalsRawInfoAndRpcPacketsLittleEndian() {
        val rawInfo = HidBrokerProtocol.encodeRawInfo(0x0483, 0xA0CB)
        val bb = ByteBuffer.wrap(rawInfo).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(HidBrokerProtocol.BUS_USB, bb.int)
        assertEquals(0x0483.toShort(), bb.short)
        assertEquals(0xA0CB.toShort(), bb.short)

        val rpcReq = ByteBuffer.allocate(5).order(ByteOrder.LITTLE_ENDIAN)
            .put(HidBrokerProtocol.OP_GET_NAME.toByte())
            .putInt(128)
            .array()
        val (op, arg) = HidBrokerProtocol.decodeRpcRequestHeader(rpcReq)
        assertEquals(HidBrokerProtocol.OP_GET_NAME, op)
        assertEquals(128, arg)
        assertEquals(HidBrokerProtocol.OP_GET_NAME, HidBrokerProtocol.decodeRpcRequestOp(rpcReq))
        assertEquals(128, HidBrokerProtocol.decodeRpcRequestArg(rpcReq))

        assertEquals(7, HidBrokerProtocol.OP_GET_MANUFACTURER)
        assertEquals(8, HidBrokerProtocol.OP_GET_SERIAL)
        assertEquals(9, HidBrokerProtocol.OP_GET_VERSION)
        val verBytes = HidBrokerProtocol.encodeVersion(0x0214)
        assertEquals(2, verBytes.size)
        assertEquals(0x14.toByte(), verBytes[0])
        assertEquals(0x02.toByte(), verBytes[1])

        val frame = HidBrokerProtocol.encodeDataFrame(byteArrayOf(0xAA.toByte(), 0x55, 0x01))
        assertEquals(5, frame.size)
        assertEquals(3, HidBrokerProtocol.decodeDataFrameLength(frame))

        val reusable = ByteArray(16)
        val encodedLen = HidBrokerProtocol.encodeDataFrameInto(byteArrayOf(0xDE.toByte(), 0xAD.toByte(), 0xBE.toByte()), 2, reusable)
        assertEquals(4, encodedLen)
        assertEquals(2, HidBrokerProtocol.decodeDataFrameLength(reusable))
        assertEquals(0xDE.toByte(), reusable[2])
        assertEquals(0xAD.toByte(), reusable[3])

        val dump = HidBrokerProtocol.formatHexDump("OUT", byteArrayOf(0x01, 0xFE.toByte()))
        assertTrue(dump.contains("[OUT len=2] 01 fe"))
    }

    @Test
    fun preservesExact64ByteFramesFor134ByteSecurityAccessSequence() {
        val chunkLens = listOf(60, 60, 14)
        var logicalTotal = 0
        for ((idx, chunkLen) in chunkLens.withIndex()) {
            val report = ByteArray(64)
            report[0] = (idx + 1).toByte()
            report[1] = chunkLen.toByte()
            for (i in 0 until chunkLen) {
                report[2 + i] = ((idx * 37 + i) and 0xFF).toByte()
            }
            val encoded = HidBrokerProtocol.encodeDataFrame(report)
            assertEquals(66, encoded.size)
            assertEquals(64, HidBrokerProtocol.decodeDataFrameLength(encoded))
            logicalTotal += (encoded[3].toInt() and 0xFF)
        }
        assertEquals(134, logicalTotal)
    }

    @Test
    fun formatsHexDumpWithLookupTableAndTruncation() {
        val empty = HidBrokerProtocol.formatHexDump("EMPTY", ByteArray(0))
        assertTrue(empty.matches(Regex("^\\[\\d{2}:\\d{2}:\\d{2}\\.\\d{3}]\\[EMPTY len=0] $")))

        val edges = HidBrokerProtocol.formatHexDump(
            "D2XX IN",
            byteArrayOf(0x00, 0x0A, 0x9F.toByte(), 0xFF.toByte()),
        )
        assertTrue(edges.endsWith("[D2XX IN len=4] 00 0a 9f ff"))

        val truncated = HidBrokerProtocol.formatHexDump(
            "TRUNC",
            byteArrayOf(0x00, 0x01, 0x02, 0x03, 0x04, 0x05),
            maxBytes = 4,
        )
        assertTrue(truncated.endsWith("[TRUNC len=6] 00 01 02 03 ..."))

        val exact80 = HidBrokerProtocol.formatHexDump("EXACT80", ByteArray(80) { it.toByte() })
        assertTrue(exact80.contains("[EXACT80 len=80] "))
        assertTrue(exact80.endsWith(" 4e 4f"))

        val over80 = HidBrokerProtocol.formatHexDump("OVER80", ByteArray(81) { it.toByte() })
        assertTrue(over80.contains("[OVER80 len=81] "))
        assertTrue(over80.endsWith(" 4e 4f ..."))
    }
}
