package io.github.trespssr.vagwine.usb

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object HidBrokerProtocol {
    const val ROLE_DATA: Byte = 'D'.code.toByte()
    const val ROLE_CONTROL: Byte = 'C'.code.toByte()
    const val ROLE_ACK: Byte = 'K'.code.toByte()

    const val OP_GET_INFO: Int = 1
    const val OP_GET_RDESC: Int = 2
    const val OP_GET_NAME: Int = 3
    const val OP_WRITE_OUT: Int = 4
    const val OP_SET_FEATURE: Int = 5
    const val OP_GET_FEATURE: Int = 6
    const val OP_GET_MANUFACTURER: Int = 7
    const val OP_GET_SERIAL: Int = 8
    const val OP_GET_VERSION: Int = 9

    const val BUS_USB: Int = 3

    // Linux asm-generic/ioctl.h bit layout (32-bit request on LP64)
    private const val IOC_NRBITS = 8
    private const val IOC_TYPEBITS = 8
    private const val IOC_SIZEBITS = 14
    private const val IOC_NRSHIFT = 0
    private const val IOC_TYPESHIFT = IOC_NRSHIFT + IOC_NRBITS
    private const val IOC_SIZESHIFT = IOC_TYPESHIFT + IOC_TYPEBITS
    private const val IOC_DIRSHIFT = IOC_SIZESHIFT + IOC_SIZEBITS

    const val IOC_READ: Int = 2
    const val IOC_WRITE: Int = 1

    fun ioc(dir: Int, type: Char, nr: Int, size: Int): Int =
        (dir shl IOC_DIRSHIFT) or
            ((type.code and 0xFF) shl IOC_TYPESHIFT) or
            ((nr and 0xFF) shl IOC_NRSHIFT) or
            ((size and 0x3FFF) shl IOC_SIZESHIFT)

    fun decodeIocType(request: Int): Char = ((request ushr IOC_TYPESHIFT) and 0xFF).toChar()
    fun decodeIocNr(request: Int): Int = (request ushr IOC_NRSHIFT) and 0xFF
    fun decodeIocSize(request: Int): Int = (request ushr IOC_SIZESHIFT) and 0x3FFF

    val HIDIOCGRDESCSIZE: Int = ioc(IOC_READ, 'H', 0x01, 4)
    val HIDIOCGRAWINFO: Int = ioc(IOC_READ, 'H', 0x03, 8)
    fun hidIocGRawName(len: Int): Int = ioc(IOC_READ, 'H', 0x04, len)

    fun encodeRawInfo(vendorId: Int, productId: Int, bustype: Int = BUS_USB): ByteArray =
        ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(bustype)
            .putShort(vendorId.toShort())
            .putShort(productId.toShort())
            .array()

    fun encodeVersion(bcdDevice: Int): ByteArray =
        ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN)
            .putShort((bcdDevice and 0xFFFF).toShort())
            .array()

    fun encodeRpcResponse(status: Int, payload: ByteArray = ByteArray(0)): ByteArray =
        ByteBuffer.allocate(8 + payload.size).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(status)
            .putInt(payload.size)
            .put(payload)
            .array()

    fun decodeRpcRequestHeader(header5: ByteArray): Pair<Int, Int> {
        require(header5.size >= 5)
        val op = header5[0].toInt() and 0xFF
        val arg = ByteBuffer.wrap(header5, 1, 4).order(ByteOrder.LITTLE_ENDIAN).int
        return op to arg
    }

    fun encodeDataFrame(payload: ByteArray): ByteArray {
        val len = payload.size.coerceAtMost(65535)
        return ByteBuffer.allocate(2 + len).order(ByteOrder.LITTLE_ENDIAN)
            .putShort(len.toShort())
            .put(payload, 0, len)
            .array()
    }

    fun decodeDataFrameLength(header2: ByteArray): Int {
        require(header2.size >= 2)
        return (header2[0].toInt() and 0xFF) or ((header2[1].toInt() and 0xFF) shl 8)
    }

    private val HEX_DIGITS = "0123456789abcdef".toCharArray()
    private val DUMP_TIME_FORMAT = ThreadLocal.withInitial { SimpleDateFormat("HH:mm:ss.SSS", Locale.US) }

    fun formatHexDump(direction: String, data: ByteArray, maxBytes: Int = 64): String {
        val shown = data.size.coerceAtMost(maxBytes.coerceAtLeast(0))
        val ts = DUMP_TIME_FORMAT.get()!!.format(Date())
        val sb = StringBuilder(24 + direction.length + shown * 3)
        sb.append('[').append(ts).append("][").append(direction).append(" len=").append(data.size).append("] ")
        for (i in 0 until shown) {
            if (i > 0) sb.append(' ')
            val b = data[i].toInt() and 0xFF
            sb.append(HEX_DIGITS[b ushr 4])
            sb.append(HEX_DIGITS[b and 0x0F])
        }
        if (data.size > shown) {
            sb.append(" ...")
        }
        return sb.toString()
    }
}
