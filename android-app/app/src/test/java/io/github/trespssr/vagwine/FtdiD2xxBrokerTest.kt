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

    @Test
    fun mapsPurgeMasksToChipCentricFtdiResetValues() {
        assertEquals(
            listOf(FtdiD2xxProtocol.SIO_PURGE_HOST_RX),
            FtdiD2xxProtocol.purgeResetValuesForMask(FtdiD2xxProtocol.FT_PURGE_RX),
        )
        assertEquals(2, FtdiD2xxProtocol.SIO_PURGE_HOST_RX)
        assertEquals(
            listOf(FtdiD2xxProtocol.SIO_PURGE_HOST_TX),
            FtdiD2xxProtocol.purgeResetValuesForMask(FtdiD2xxProtocol.FT_PURGE_TX),
        )
        assertEquals(1, FtdiD2xxProtocol.SIO_PURGE_HOST_TX)
        assertEquals(
            listOf(FtdiD2xxProtocol.SIO_PURGE_HOST_RX, FtdiD2xxProtocol.SIO_PURGE_HOST_TX),
            FtdiD2xxProtocol.purgeResetValuesForMask(FtdiD2xxProtocol.FT_PURGE_RX or FtdiD2xxProtocol.FT_PURGE_TX),
        )
        assertEquals(emptyList<Int>(), FtdiD2xxProtocol.purgeResetValuesForMask(0))
    }

    @Test
    fun encodesMultiChannelIndicesAndClampsBmLatency() {
        // Single-channel FT232R keeps bit 0 divisor MSB in wIndex and 1ms latency
        assertEquals(1, FtdiD2xxProtocol.encodeBaudIndex(1, FtdiD2xxProtocol.FT_DEVICE_232R, 1))
        assertEquals(0, FtdiD2xxProtocol.encodeDivisorIndex(FtdiD2xxProtocol.FT_DEVICE_232R, 1))
        assertEquals(0x0100, FtdiD2xxProtocol.encodeFlowIndex(0x0100, FtdiD2xxProtocol.FT_DEVICE_232R, 1))
        assertEquals(1, FtdiD2xxProtocol.clampLatencyMs(1, FtdiD2xxProtocol.FT_DEVICE_232R))

        // Multi-channel FT2232H / FT4232H Channel A requires channel in low byte and MSB in bit 8
        assertEquals(0x0101, FtdiD2xxProtocol.encodeBaudIndex(1, FtdiD2xxProtocol.FT_DEVICE_2232H, 1))
        assertEquals(0x0001, FtdiD2xxProtocol.encodeBaudIndex(0, FtdiD2xxProtocol.FT_DEVICE_2232C, 1))
        assertEquals(1, FtdiD2xxProtocol.encodeDivisorIndex(FtdiD2xxProtocol.FT_DEVICE_2232H, 1))
        assertEquals(0x0101, FtdiD2xxProtocol.encodeFlowIndex(0x0100, FtdiD2xxProtocol.FT_DEVICE_2232H, 1))
        assertEquals(0x0102, FtdiD2xxProtocol.encodeBaudIndex(1, FtdiD2xxProtocol.FT_DEVICE_4232H, 2))
        assertEquals(0x0402, FtdiD2xxProtocol.encodeFlowIndex(0x0400, FtdiD2xxProtocol.FT_DEVICE_4232H, 2))

        // FT232BM hardware minimum latency timer is 2ms
        assertEquals(2, FtdiD2xxProtocol.clampLatencyMs(1, FtdiD2xxProtocol.FT_DEVICE_BM))
        assertEquals(2, FtdiD2xxProtocol.clampLatencyMs(2, FtdiD2xxProtocol.FT_DEVICE_BM))
        assertEquals(16, FtdiD2xxProtocol.clampLatencyMs(16, FtdiD2xxProtocol.FT_DEVICE_BM))
    }

    @Test
    fun shouldDropAfterPurgeHandlesPreemptionAndPreservesPostPurgeReplies() {
        val baseNs = 1_000_000_000L
        // No purge occurred
        assertFalse(
            FtdiD2xxProtocol.shouldDropAfterPurge(
                startPurgeGen = 4,
                currentPurgeGen = 4,
                purgeInFlight = false,
                completedNs = baseNs,
                purgeCompletedNs = baseNs - 5_000_000L,
                txSeqBefore = 1L,
                txSeqCurrent = 1L,
            ),
        )
        // Purge still in flight
        assertTrue(
            FtdiD2xxProtocol.shouldDropAfterPurge(
                startPurgeGen = 4,
                currentPurgeGen = 5,
                purgeInFlight = true,
                completedNs = baseNs + 5_000_000L,
                purgeCompletedNs = baseNs,
                txSeqBefore = 1L,
                txSeqCurrent = 2L,
            ),
        )
        // Stale read completed before purgeCompletedNs, even if preempted across a subsequent TX write
        assertTrue(
            FtdiD2xxProtocol.shouldDropAfterPurge(
                startPurgeGen = 4,
                currentPurgeGen = 6,
                purgeInFlight = false,
                completedNs = baseNs - 100_000L,
                purgeCompletedNs = baseNs,
                txSeqBefore = 1L,
                txSeqCurrent = 2L,
            ),
        )
        // Trailing stale USB packet within 2ms drain window without any intervening TX
        assertTrue(
            FtdiD2xxProtocol.shouldDropAfterPurge(
                startPurgeGen = 4,
                currentPurgeGen = 6,
                purgeInFlight = false,
                completedNs = baseNs + 500_000L,
                purgeCompletedNs = baseNs,
                txSeqBefore = 1L,
                txSeqCurrent = 1L,
            ),
        )
        // Fresh ECU/dongle reply after intervening TX write must be preserved immediately
        assertFalse(
            FtdiD2xxProtocol.shouldDropAfterPurge(
                startPurgeGen = 4,
                currentPurgeGen = 6,
                purgeInFlight = false,
                completedNs = baseNs + 500_000L,
                purgeCompletedNs = baseNs,
                txSeqBefore = 1L,
                txSeqCurrent = 2L,
            ),
        )
        // Unsolicited post-purge byte after 2ms drain window is preserved
        assertFalse(
            FtdiD2xxProtocol.shouldDropAfterPurge(
                startPurgeGen = 4,
                currentPurgeGen = 6,
                purgeInFlight = false,
                completedNs = baseNs + 2_500_000L,
                purgeCompletedNs = baseNs,
                txSeqBefore = 1L,
                txSeqCurrent = 1L,
            ),
        )
    }

    @Test
    fun ringBufferPurgeGenerationGuardsAgainstPostDecisionPurge() {
        val ring = FtdiRingBuffer(capacity = 64)
        val genBefore = ring.purgeGeneration()
        ring.purge()
        assertEquals(genBefore + 1, ring.purgeGeneration())

        // Stale append using pre-purge generation is rejected without setting RXCHAR
        val staleRc = ring.appendIfPurgeGenMatches(byteArrayOf(0x11, 0x22), genBefore, recordRxCharEvent = true)
        assertEquals(-1, staleRc)
        assertEquals(0, ring.count())
        assertEquals(0, ring.consumeEvents())

        // Fresh append using current generation succeeds and atomically sets RXCHAR
        val freshRc = ring.appendIfPurgeGenMatches(byteArrayOf(0x33, 0x44), genBefore + 1, recordRxCharEvent = true)
        assertEquals(0, freshRc)
        assertEquals(2, ring.count())
        val (rxCount, ev) = ring.consumeStatus()
        assertEquals(2, rxCount)
        assertEquals(FtdiD2xxProtocol.FT_EVENT_RXCHAR, ev)
    }

    @Test
    fun ringBufferDecouplesWaitForEventFromConsumeStatus() {
        val ring = FtdiRingBuffer(capacity = 64)
        ring.recordEvent(FtdiD2xxProtocol.FT_EVENT_MODEM_STATUS)

        // waitForEvent wakes once on MODEM_STATUS without clearing eventDWord for FT_GetStatus
        assertEquals(
            FtdiD2xxProtocol.FT_EVENT_MODEM_STATUS,
            ring.waitForEvent(FtdiD2xxProtocol.FT_EVENT_MODEM_STATUS, timeoutMs = 50),
        )
        assertEquals(
            0,
            ring.waitForEvent(FtdiD2xxProtocol.FT_EVENT_MODEM_STATUS, timeoutMs = 20),
        )
        assertEquals(0 to FtdiD2xxProtocol.FT_EVENT_MODEM_STATUS, ring.consumeStatus())
        assertEquals(0 to 0, ring.consumeStatus())

        // Consuming status directly also clears pending wait notification so waitForEvent won't fire spuriously
        ring.recordEvent(FtdiD2xxProtocol.FT_EVENT_MODEM_STATUS)
        assertEquals(0 to FtdiD2xxProtocol.FT_EVENT_MODEM_STATUS, ring.consumeStatus())
        assertEquals(
            0,
            ring.waitForEvent(FtdiD2xxProtocol.FT_EVENT_MODEM_STATUS, timeoutMs = 20),
        )
    }
}
