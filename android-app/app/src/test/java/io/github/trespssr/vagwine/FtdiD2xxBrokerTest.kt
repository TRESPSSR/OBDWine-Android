package io.github.trespssr.vagwine

import io.github.trespssr.vagwine.usb.FtdiD2xxProtocol
import io.github.trespssr.vagwine.usb.FtdiRingBuffer
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FtdiD2xxBrokerTest {
    @Test
    fun encodesStandardAndAutomotiveBaudDivisorsCorrectly() {
        // 3_000_000 / 9600 = 312.5 => intDiv=312, subInt(0.5 -> 1) => 312 | (1 << 14) = 0x4138
        assertEquals(0x4138 to 0, FtdiD2xxProtocol.encodeBaudDivisor(9600))
        // 3_000_000 / 10400 = 288.46 -> 288.5 => intDiv=288, subInt=1 => 0x4120
        assertEquals(0x4120 to 0, FtdiD2xxProtocol.encodeBaudDivisor(10400))
        // 3_000_000 / 4800 = 625 => intDiv=625, frac=0 => 0x0271
        assertEquals(0x0271 to 0, FtdiD2xxProtocol.encodeBaudDivisor(4800))
        // 3_000_000 / 1200 = 2500 => 0x09C4
        assertEquals(0x09C4 to 0, FtdiD2xxProtocol.encodeBaudDivisor(1200))
        // 3_000_000 / 38400 = 78.125 => intDiv=78, frac=1 (subInt=3) => 78 | (3 << 14) = 0xC04E
        assertEquals(0xC04E to 0, FtdiD2xxProtocol.encodeBaudDivisor(38400))
        // 3_000_000 / 115200 = 26.04 -> 26 => 26 = 0x001A
        assertEquals(0x001A to 0, FtdiD2xxProtocol.encodeBaudDivisor(115200))
    }

    @Test
    fun stripsTwoByteFtdiStatusHeadersAcrossMultiple64BytePackets() {
        val pkt1 = ByteArray(64) { i -> if (i == 0) 0x01 else if (i == 1) 0x60 else (i - 2).toByte() }
        val pkt2 = byteArrayOf(0x11, 0x60, 0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte())
        val raw = pkt1 + pkt2

        val (modemStatus, payload) = FtdiD2xxProtocol.stripBulkInPackets(raw, raw.size, maxPacketSize = 64)
        assertEquals(0x6011, modemStatus)
        assertEquals(62 + 3, payload.size)
        assertEquals(0.toByte(), payload[0])
        assertEquals(61.toByte(), payload[61])
        assertEquals(0xAA.toByte(), payload[62])
        assertEquals(0xBB.toByte(), payload[63])
        assertEquals(0xCC.toByte(), payload[64])
    }

    @Test
    fun mapsBcdDeviceToFtdiChipTypes() {
        assertEquals(FtdiD2xxProtocol.FT_DEVICE_AM, FtdiD2xxProtocol.chipTypeFromBcdDevice(0x0200))
        assertEquals(FtdiD2xxProtocol.FT_DEVICE_BM, FtdiD2xxProtocol.chipTypeFromBcdDevice(0x0400))
        assertEquals(FtdiD2xxProtocol.FT_DEVICE_232R, FtdiD2xxProtocol.chipTypeFromBcdDevice(0x0600))
        assertEquals(FtdiD2xxProtocol.FT_DEVICE_232H, FtdiD2xxProtocol.chipTypeFromBcdDevice(0x0900))
    }

    @Test
    fun buildsDeviceInfoAndRpcResponseFraming() {
        val info = FtdiD2xxProtocol.buildDeviceInfoPayload(
            count = 1,
            flags = 0,
            chipType = FtdiD2xxProtocol.FT_DEVICE_232R,
            vendorId = 0x0403,
            productId = 0xFA24,
            locId = 1002,
            serial = "RT000001",
            description = "Ross-Tech HEX-USB",
        )
        assertEquals(100, info.size)
        val ib = ByteBuffer.wrap(info).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(1, ib.int)
        assertEquals(0, ib.int)
        assertEquals(FtdiD2xxProtocol.FT_DEVICE_232R, ib.int)
        assertEquals(0x0403FA24, ib.int)
        assertEquals(1002, ib.int)

        val frame = FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_OK, byteArrayOf(0x12, 0x34))
        val fb = ByteBuffer.wrap(frame).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(FtdiD2xxProtocol.MAGIC, fb.int)
        assertEquals(FtdiD2xxProtocol.FT_OK, fb.int)
        assertEquals(2, fb.int)
        val tail = ByteArray(2).also { fb.get(it) }
        assertArrayEquals(byteArrayOf(0x12, 0x34), tail)
    }

    @Test
    fun ringBufferPrefetchesUpToMaxFetchBytesInSingleRead() {
        val ring = FtdiRingBuffer(capacity = 512)
        val payload = ByteArray(204) { (it and 0xFF).toByte() }
        ring.append(payload)

        val got = ring.read(minBytes = 1, maxFetchBytes = 4096, timeoutMs = 500)
        assertArrayEquals(payload, got)
        assertEquals(0, ring.count())
    }

    @Test
    fun ringBufferWaitsForMinBytesThenReturnsAllAvailable() {
        val ring = FtdiRingBuffer(capacity = 512)
        val firstChunk = ByteArray(6) { (it + 1).toByte() }
        val secondChunk = ByteArray(18) { (it + 10).toByte() }
        ring.append(firstChunk)

        val started = CountDownLatch(1)
        val producerDone = CountDownLatch(1)
        val producer = Thread {
            started.await(1, TimeUnit.SECONDS)
            Thread.sleep(40)
            ring.append(secondChunk)
            producerDone.countDown()
        }
        producer.start()
        started.countDown()

        val got = ring.read(minBytes = 20, maxFetchBytes = 64, timeoutMs = 1000)
        assertTrue(producerDone.await(1, TimeUnit.SECONDS))
        assertArrayEquals(firstChunk + secondChunk, got)
        assertEquals(0, ring.count())
    }

    @Test
    fun ringBufferReturnsPartialBytesOnTimeoutWithoutHanging() {
        val ring = FtdiRingBuffer(capacity = 256)
        val partial = byteArrayOf(0x4D, 0x04, 0xFE.toByte(), 0xB7.toByte())
        ring.append(partial)

        val t0 = System.currentTimeMillis()
        val got = ring.read(minBytes = 20, maxFetchBytes = 20, timeoutMs = 60)
        val elapsed = System.currentTimeMillis() - t0
        assertArrayEquals(partial, got)
        assertTrue("Expected timeout near 60ms, elapsed=${elapsed}ms", elapsed in 40..500)
        assertEquals(0, ring.count())
    }

    @Test
    fun ringBufferPreservesOrderAcrossWrapAroundAndClearsRxcharOnPurge() {
        val ring = FtdiRingBuffer(capacity = 32)
        val initial = ByteArray(24) { it.toByte() }
        ring.append(initial)
        assertArrayEquals(initial.copyOfRange(0, 16), ring.read(minBytes = 16, maxFetchBytes = 16, timeoutMs = 50))

        val wrapPayload = ByteArray(20) { (100 + it).toByte() }
        ring.append(wrapPayload)
        val combined = ring.read(minBytes = 28, maxFetchBytes = 32, timeoutMs = 50)
        assertArrayEquals(initial.copyOfRange(16, 24) + wrapPayload, combined)
        assertEquals(0, ring.count())

        ring.append(byteArrayOf(0x55, 0x66))
        ring.recordEvent(FtdiD2xxProtocol.FT_EVENT_RXCHAR or FtdiD2xxProtocol.FT_EVENT_MODEM_STATUS)
        ring.purge()
        assertEquals(0, ring.count())
        val evAfterPurge = ring.consumeEvents()
        assertEquals(FtdiD2xxProtocol.FT_EVENT_MODEM_STATUS, evAfterPurge)
    }

    @Test
    fun ringBufferTracksOverrunDropsAndWaitForSpaceBackpressure() {
        val ring = FtdiRingBuffer(capacity = 16)
        ring.append(ByteArray(12) { 1 })
        assertEquals(4, ring.freeSpace())
        assertFalse(ring.waitForSpace(needed = 8, timeoutMs = 30))

        // Appending 10 bytes when only 4 are free drops 6 oldest bytes and tracks overrunDrops.
        ring.append(ByteArray(10) { 2 })
        assertEquals(6L, ring.overrunDrops.get())
        assertEquals(16, ring.count())

        assertEquals(0x1A, FtdiD2xxProtocol.CMD_AUTH)
        assertEquals(0x1B, FtdiD2xxProtocol.CMD_GET_QUEUE_STATUS)
        assertEquals(0x1C, FtdiD2xxProtocol.CMD_SET_TIMEOUTS)

        val payload = byteArrayOf(0x11, 0x22, 0x33)
        val resp = FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_OK, payload)
        val bb = ByteBuffer.wrap(resp).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(FtdiD2xxProtocol.MAGIC, bb.int)
        assertEquals(FtdiD2xxProtocol.FT_OK, bb.int)
        assertEquals(payload.size, bb.int)
        val body = ByteArray(payload.size)
        bb.get(body)
        assertArrayEquals(payload, body)
    }
}
