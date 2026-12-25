package io.github.trespssr.vagwine.usb

import java.nio.ByteBuffer
import java.nio.ByteOrder

object FtdiD2xxProtocol {
    const val MAGIC = 0x56465444 // "VFTD"

    const val FT_OK = 0
    const val FT_INVALID_HANDLE = 1
    const val FT_DEVICE_NOT_FOUND = 2
    const val FT_DEVICE_NOT_OPENED = 3
    const val FT_IO_ERROR = 4
    const val FT_INVALID_PARAMETER = 6
    const val FT_NOT_SUPPORTED = 17

    const val FT_DEVICE_BM = 0
    const val FT_DEVICE_AM = 1
    const val FT_DEVICE_100AX = 2
    const val FT_DEVICE_2232C = 4
    const val FT_DEVICE_232R = 5
    const val FT_DEVICE_2232H = 6
    const val FT_DEVICE_4232H = 7
    const val FT_DEVICE_232H = 8
    const val FT_DEVICE_X_SERIES = 9

    const val FT_PURGE_RX = 1
    const val FT_PURGE_TX = 2
    // FTDI SIO_RESET wValue is chip-centric (USB-side): 1 clears USB-RX (host TX / UART OUT),
    // 2 clears USB-TX (host RX / UART IN) — matches libftdi SIO_TCOFLUSH/SIO_TCIFLUSH
    // and usb-serial-for-android FtdiSerialDriver.purgeHwBuffers().
    const val SIO_PURGE_HOST_TX = 1
    const val SIO_PURGE_HOST_RX = 2
    const val FT_EVENT_RXCHAR = 1
    const val FT_EVENT_MODEM_STATUS = 2

    const val CMD_LIST_INFO = 0x01
    const val CMD_OPEN = 0x02
    const val CMD_CLOSE = 0x03
    const val CMD_RESET = 0x04
    const val CMD_PURGE = 0x05
    const val CMD_SET_BAUD = 0x06
    const val CMD_SET_DIVISOR = 0x07
    const val CMD_SET_DATA = 0x08
    const val CMD_SET_FLOW = 0x09
    const val CMD_SET_MODEM_CTRL = 0x0A
    const val CMD_SET_LATENCY = 0x0B
    const val CMD_GET_LATENCY = 0x0C
    const val CMD_SET_CHARS = 0x0D
    const val CMD_SET_BITMODE = 0x0E
    const val CMD_GET_BITMODE = 0x0F
    const val CMD_GET_MODEM_STATUS = 0x10
    const val CMD_GET_STATUS = 0x11
    const val CMD_READ = 0x12
    const val CMD_WRITE = 0x13
    const val CMD_READ_EE = 0x14
    const val CMD_WAIT_EVENT = 0x15
    const val CMD_AUTH = 0x1A
    const val CMD_GET_QUEUE_STATUS = 0x1B
    const val CMD_SET_TIMEOUTS = 0x1C

    const val FLAG_RX_PUMP = 0x0001

    private val SUB_INT_ENCODE = intArrayOf(0, 3, 2, 4, 1, 5, 6, 7)
    private val SUB_INT_DECODE = intArrayOf(0, 4, 2, 1, 3, 5, 6, 7)

    fun chipTypeFromBcdDevice(bcdDevice: Int): Int = when (bcdDevice and 0xFF00) {
        0x0200 -> FT_DEVICE_AM
        0x0400 -> FT_DEVICE_BM
        0x0500 -> FT_DEVICE_2232C
        0x0600 -> FT_DEVICE_232R
        0x0700 -> FT_DEVICE_2232H
        0x0800 -> FT_DEVICE_4232H
        0x0900 -> FT_DEVICE_232H
        0x1000 -> FT_DEVICE_X_SERIES
        else -> FT_DEVICE_232R
    }

    fun isMultiChannelChip(chipType: Int): Boolean =
        chipType == FT_DEVICE_2232C || chipType == FT_DEVICE_2232H || chipType == FT_DEVICE_4232H

    fun purgeResetValuesForMask(mask: Int): List<Int> {
        val values = ArrayList<Int>(2)
        if ((mask and FT_PURGE_RX) != 0) values.add(SIO_PURGE_HOST_RX)
        if ((mask and FT_PURGE_TX) != 0) values.add(SIO_PURGE_HOST_TX)
        return values
    }

    fun encodeBaudIndex(wIdxRaw: Int, chipType: Int, channelIndex: Int): Int =
        if (isMultiChannelChip(chipType) || channelIndex > 1) {
            ((wIdxRaw and 0x01) shl 8) or (channelIndex and 0xFF)
        } else {
            wIdxRaw and 0xFFFF
        }

    fun encodeDivisorIndex(chipType: Int, channelIndex: Int): Int =
        if (isMultiChannelChip(chipType) || channelIndex > 1) (channelIndex and 0xFF) else 0

    fun encodeFlowIndex(flow: Int, chipType: Int, channelIndex: Int): Int =
        (flow and 0xFF00) or (if (isMultiChannelChip(chipType) || channelIndex > 1) (channelIndex and 0xFF) else 0)

    fun clampLatencyMs(latencyMs: Int, chipType: Int): Int =
        if (chipType == FT_DEVICE_BM && latencyMs < 2) 2 else latencyMs.coerceIn(1, 255)

    fun isModemStatusCacheFresh(
        lastUpdatedNs: Long,
        nowNs: Long,
        maxAgeNs: Long = 20_000_000L,
    ): Boolean {
        if (lastUpdatedNs == 0L) return false
        val age = nowNs - lastUpdatedNs
        return age in 0L..maxAgeNs
    }

    fun shouldDropAfterPurge(
        startPurgeGen: Int,
        currentPurgeGen: Int,
        purgeInFlight: Boolean,
        completedNs: Long,
        purgeCompletedNs: Long,
        txSeqBefore: Long,
        txSeqCurrent: Long,
        drainWindowNs: Long = 2_000_000L,
    ): Boolean {
        if (purgeInFlight) return true
        if (currentPurgeGen == startPurgeGen) return false
        val elapsedSincePurgeNs = completedNs - purgeCompletedNs
        if (elapsedSincePurgeNs < 0L) return true
        return txSeqCurrent == txSeqBefore && elapsedSincePurgeNs < drainWindowNs
    }

    /**
     * Computes `(wValue, wIndex)` for `SIO_SET_BAUDRATE_REQUEST` on classic FTDI AM/BM/232R chips
     * from a desired baud rate (`3_000_000` Hz base clock with 1/8 sub-integer encoding).
     */
    fun encodeBaudDivisor(baud: Int): Pair<Int, Int> {
        if (baud <= 0) return 0 to 0
        if (baud >= 3_000_000) return 0 to 0
        if (baud in 1_750_000..2_500_000) return 1 to 0

        val best24 = ((24_000_000L + baud / 2L) / baud).coerceIn(16L, (0x3FFFL shl 3) or 7L)
        val intDiv = (best24 ushr 3).toInt()
        val fracIdx = (best24 and 0x07L).toInt()
        val subBits = SUB_INT_ENCODE[fracIdx]
        val encoded = (intDiv and 0x3FFF) or (subBits shl 14)
        val wValue = encoded and 0xFFFF
        val wIndex = (encoded ushr 16) and 0xFFFF
        return wValue to wIndex
    }

    /**
     * Decodes a classic FTDI AM/BM/232R baud divisor (`wValue` plus optional bit 16 from `wIndex`)
     * back to the closest baud rate.
     */
    fun decodeBaudFromDivisor(divisor: Int): Int {
        if (divisor == 0) return 3_000_000
        if (divisor == 1) return 2_000_000
        val intDiv = divisor and 0x3FFF
        val subBits = (divisor ushr 14) and 0x07
        val fracIdx = SUB_INT_DECODE[subBits]
        val div24 = (intDiv.toLong() shl 3) or fracIdx.toLong()
        if (div24 <= 0L) return 0
        return ((24_000_000L + div24 / 2L) / div24).toInt()
    }

    fun encodeDataWord(bits: Int, stopBits: Int, parity: Int): Int =
        (bits and 0xFF) or
            ((parity and 0x07) shl 8) or
            when (stopBits) {
                1 -> 1 shl 11
                2 -> 2 shl 11
                else -> 0
            }

    /**
     * Zero-allocation variant of [stripBulkInPackets] that writes stripped payload bytes into [out]
     * (must have `out.size >= minOf(length, raw.size)`) and returns
     * `(lastModemStatus.toLong() shl 32) or (outLen.toLong() and 0xFFFFFFFFL)`.
     */
    fun stripBulkInPacketsInto(raw: ByteArray, length: Int, maxPacketSize: Int, out: ByteArray): Long {
        val pktSize = maxPacketSize.coerceAtLeast(3)
        val limit = minOf(length, raw.size, out.size)
        if (limit <= 0) return 0L

        var outLen = 0
        var lastModemStatus = 0
        var off = 0
        while (off < limit) {
            val chunk = minOf(pktSize, limit - off)
            if (chunk >= 2) {
                val b0 = raw[off].toInt() and 0xFF
                val b1 = raw[off + 1].toInt() and 0xFF
                lastModemStatus = b0 or (b1 shl 8)
                val dataLen = chunk - 2
                if (dataLen > 0) {
                    System.arraycopy(raw, off + 2, out, outLen, dataLen)
                    outLen += dataLen
                }
            }
            off += pktSize
        }
        return (lastModemStatus.toLong() shl 32) or (outLen.toLong() and 0xFFFFFFFFL)
    }

    /**
     * Strips the leading 2-byte FTDI status header from each USB bulk-IN chunk (up to [maxPacketSize] bytes)
     * and returns `(modemStatusPair, payloadBytes)`.
     */
    fun stripBulkInPackets(raw: ByteArray, length: Int, maxPacketSize: Int): Pair<Int, ByteArray> {
        val limit = length.coerceAtMost(raw.size)
        if (limit <= 0) return 0 to ByteArray(0)

        val out = ByteArray(limit)
        val packed = stripBulkInPacketsInto(raw, limit, maxPacketSize, out)
        val lastModemStatus = (packed ushr 32).toInt()
        val outLen = packed.toInt()
        return lastModemStatus to if (outLen == 0) ByteArray(0) else out.copyOf(outLen)
    }

    fun buildDeviceInfoPayload(
        count: Int,
        flags: Int,
        chipType: Int,
        vendorId: Int,
        productId: Int,
        locId: Int,
        serial: String,
        description: String,
        manufacturer: String = "",
    ): ByteArray {
        val buf = ByteBuffer.allocate(20 + 16 + 64 + 32).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(count)
        buf.putInt(flags)
        buf.putInt(chipType)
        buf.putInt(((vendorId and 0xFFFF) shl 16) or (productId and 0xFFFF))
        buf.putInt(locId)
        val serialBytes = ByteArray(16)
        serial.toByteArray(Charsets.US_ASCII).let {
            System.arraycopy(it, 0, serialBytes, 0, minOf(it.size, 15))
        }
        buf.put(serialBytes)
        val descBytes = ByteArray(64)
        description.toByteArray(Charsets.US_ASCII).let {
            System.arraycopy(it, 0, descBytes, 0, minOf(it.size, 63))
        }
        buf.put(descBytes)
        val mfgBytes = ByteArray(32)
        manufacturer.toByteArray(Charsets.US_ASCII).let {
            System.arraycopy(it, 0, mfgBytes, 0, minOf(it.size, 31))
        }
        buf.put(mfgBytes)
        return buf.array()
    }

    fun buildResponse(status: Int, payload: ByteArray = ByteArray(0)): ByteArray {
        val buf = ByteBuffer.allocate(12 + payload.size).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(MAGIC)
        buf.putInt(status)
        buf.putInt(payload.size)
        if (payload.isNotEmpty()) buf.put(payload)
        return buf.array()
    }
}
