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

        val frame = HidBrokerProtocol.encodeDataFrame(byteArrayOf(0xAA.toByte(), 0x55, 0x01))
        assertEquals(5, frame.size)
        assertEquals(3, HidBrokerProtocol.decodeDataFrameLength(frame))

        val dump = HidBrokerProtocol.formatHexDump("OUT", byteArrayOf(0x01, 0xFE.toByte()))
        assertTrue(dump.contains("[OUT len=2] 01 fe"))
    }
}
