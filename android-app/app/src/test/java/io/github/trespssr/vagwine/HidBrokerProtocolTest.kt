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
}
