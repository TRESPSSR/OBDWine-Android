package io.github.trespssr.vagwine.usb

import android.hardware.usb.UsbDeviceConnection

data class HidReportDescriptorMeta(
    val usesReportIds: Boolean,
    val maxFeatureReportBytes: Int,
)

object UsbDescriptorHelper {
    fun parseBcdDevice(rawDescriptors: ByteArray?): Int? {
        if (rawDescriptors == null || rawDescriptors.size < 14) return null
        return (rawDescriptors[12].toInt() and 0xFF) or
            ((rawDescriptors[13].toInt() and 0xFF) shl 8)
    }

    fun readUsbStringDescriptor(
        conn: UsbDeviceConnection,
        rawDescriptors: ByteArray?,
        deviceDescIndexOffset: Int,
    ): String? {
        if (rawDescriptors == null || deviceDescIndexOffset < 0 || deviceDescIndexOffset >= rawDescriptors.size) {
            return null
        }
        val idx = rawDescriptors[deviceDescIndexOffset].toInt() and 0xFF
        if (idx == 0) return null

        val buf = ByteArray(256)
        var n = conn.controlTransfer(0x80, 0x06, 0x0300 or idx, 0x0409, buf, buf.size, 500)
        if (n < 4) {
            n = conn.controlTransfer(0x80, 0x06, 0x0300 or idx, 0x0000, buf, buf.size, 500)
        }
        if (n < 4) return null

        val descLen = (buf[0].toInt() and 0xFF).coerceAtMost(n)
        if (descLen < 4 || (buf[1].toInt() and 0xFF) != 0x03) return null
        val strByteLen = (descLen - 2) and 0xFE
        if (strByteLen <= 0) return null

        return String(buf, 2, strByteLen, Charsets.UTF_16LE)
            .trim('\u0000', ' ', '\t', '\r', '\n')
            .takeIf { it.isNotBlank() }
    }

    fun parseHidReportDescriptorLength(
        rawDescriptors: ByteArray?,
        interfaceNumber: Int,
    ): Int? {
        if (rawDescriptors == null || rawDescriptors.size < 2) return null
        var off = 0
        var inTargetInterface = false
        while (off + 2 <= rawDescriptors.size) {
            val bLength = rawDescriptors[off].toInt() and 0xFF
            val bType = rawDescriptors[off + 1].toInt() and 0xFF
            if (bLength < 2 || off + bLength > rawDescriptors.size) break

            when {
                bType == 0x04 && bLength >= 9 -> {
                    val ifaceNum = rawDescriptors[off + 2].toInt() and 0xFF
                    inTargetInterface = ifaceNum == interfaceNumber
                }
                inTargetInterface && bType == 0x21 && bLength >= 9 -> {
                    val numDesc = rawDescriptors[off + 5].toInt() and 0xFF
                    var subOff = off + 6
                    for (i in 0 until numDesc) {
                        if (subOff + 3 > off + bLength) break
                        val subType = rawDescriptors[subOff].toInt() and 0xFF
                        if (subType == 0x22) {
                            val len = (rawDescriptors[subOff + 1].toInt() and 0xFF) or
                                ((rawDescriptors[subOff + 2].toInt() and 0xFF) shl 8)
                            if (len in 1..4096) return len
                        }
                        subOff += 3
                    }
                }
            }
            off += bLength
        }
        return null
    }

    fun parseHidReportDescriptorMeta(rdesc: ByteArray): HidReportDescriptorMeta {
        var off = 0
        var reportSize = 0
        var reportCount = 0
        var curReportId = 0
        var usesReportIds = false
        val featureBitsByReportId = linkedMapOf<Int, Int>()
        val globalStack = ArrayList<Triple<Int, Int, Int>>()

        while (off < rdesc.size) {
            val prefix = rdesc[off].toInt() and 0xFF
            if (prefix == 0xFE) {
                if (off + 2 >= rdesc.size) break
                val dataSize = rdesc[off + 1].toInt() and 0xFF
                off += 3 + dataSize
                continue
            }

            val sizeCode = prefix and 0x03
            val dataLen = if (sizeCode == 3) 4 else sizeCode
            val type = (prefix ushr 2) and 0x03
            val tag = (prefix ushr 4) and 0x0F
            if (off + 1 + dataLen > rdesc.size) break

            var value = 0
            for (i in 0 until dataLen) {
                value = value or ((rdesc[off + 1 + i].toInt() and 0xFF) shl (8 * i))
            }

            when {
                type == 1 && tag == 7 -> reportSize = value // Global Report Size
                type == 1 && tag == 8 -> {
                    curReportId = value
                    if (value != 0) usesReportIds = true // Global Report ID
                }
                type == 1 && tag == 9 -> reportCount = value // Global Report Count
                type == 1 && tag == 10 -> { // Global Push
                    globalStack.add(Triple(reportSize, curReportId, reportCount))
                }
                type == 1 && tag == 11 -> { // Global Pop
                    if (globalStack.isNotEmpty()) {
                        val (rs, rid, rc) = globalStack.removeAt(globalStack.lastIndex)
                        reportSize = rs
                        curReportId = rid
                        reportCount = rc
                    }
                }
                type == 0 && tag == 11 -> {
                    // Main Feature item: accumulate bits per report ID
                    val bits = reportSize * reportCount
                    if (bits > 0) {
                        featureBitsByReportId[curReportId] =
                            (featureBitsByReportId[curReportId] ?: 0) + bits
                    }
                }
            }
            off += 1 + dataLen
        }

        val maxFeatureBytes = featureBitsByReportId.values.maxOfOrNull { (it + 7) / 8 } ?: 0
        return HidReportDescriptorMeta(
            usesReportIds = usesReportIds,
            maxFeatureReportBytes = maxFeatureBytes,
        )
    }

    fun normalizeFeatureOutPayload(
        payload: ByteArray,
        meta: HidReportDescriptorMeta,
    ): Pair<Int, ByteArray> {
        if (meta.usesReportIds) {
            val reportId = if (payload.isNotEmpty()) payload[0].toInt() and 0xFF else 0
            return reportId to payload
        }
        val shouldStripLeadingZero = payload.size > 1 &&
            payload[0] == 0.toByte() &&
            (meta.maxFeatureReportBytes <= 0 || payload.size == meta.maxFeatureReportBytes + 1)
        val wirePayload = if (shouldStripLeadingZero) {
            payload.copyOfRange(1, payload.size)
        } else {
            payload
        }
        return 0 to wirePayload
    }

    fun normalizeControlOutReportId(
        payload: ByteArray,
        usesReportIds: Boolean,
    ): Int = if (usesReportIds && payload.isNotEmpty()) {
        payload[0].toInt() and 0xFF
    } else {
        0
    }
}
