package io.github.trespssr.vagwine.usb

import java.nio.ByteBuffer
import java.nio.ByteOrder

object SerialCtrlProtocol {
    const val MAGIC = 0x5343544C // "SCTL" little-endian
    const val VERSION = 1
    const val FRAME_BYTES = 20

    const val OP_GET_CONFIG = 1
    const val OP_SET_BAUD = 2
    const val OP_SET_LINE = 3
    const val OP_SET_BREAK = 4
    const val OP_SET_MODEM = 5
    const val OP_GET_MODEM = 6
    const val OP_PURGE = 7

    const val STATUS_OK = 0
    const val ERR_EIO = -5
    const val ERR_ENODEV = -19
    const val ERR_EINVAL = -22
    const val ERR_ENOTSUP = -95

    // Windows ntddser.h constants
    const val STOPBITS_1 = 0
    const val STOPBITS_1_5 = 1
    const val STOPBITS_2 = 2

    const val PARITY_NONE = 0
    const val PARITY_ODD = 1
    const val PARITY_EVEN = 2
    const val PARITY_MARK = 3
    const val PARITY_SPACE = 4

    const val MODEM_DTR = 0x01
    const val MODEM_RTS = 0x02
    const val MODEM_CTS = 0x04
    const val MODEM_DSR = 0x08
    const val MODEM_RI = 0x10
    const val MODEM_CD = 0x20

    const val PURGE_TXABORT = 0x01
    const val PURGE_RXABORT = 0x02
    const val PURGE_TXCLEAR = 0x04
    const val PURGE_RXCLEAR = 0x08

    fun packLineControl(dataBits: Int, stopBitsWin: Int, parityWin: Int): Int =
        (dataBits and 0xFF) or
            ((stopBitsWin and 0xFF) shl 8) or
            ((parityWin and 0xFF) shl 16)

    fun decodeRequest(frame20: ByteArray): SerialCtrlRequest? {
        if (frame20.size != FRAME_BYTES) return null
        val buf = ByteBuffer.wrap(frame20).order(ByteOrder.LITTLE_ENDIAN)
        val magic = buf.int
        if (magic != MAGIC) return null
        val verOp = buf.int
        val version = (verOp ushr 16) and 0xFFFF
        val op = verOp and 0xFFFF
        if (version != VERSION) return null
        return SerialCtrlRequest(
            op = op,
            arg0 = buf.int,
            arg1 = buf.int,
            arg2 = buf.int,
        )
    }

    fun encodeRequest(req: SerialCtrlRequest): ByteArray =
        ByteBuffer.allocate(FRAME_BYTES).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(MAGIC)
            .putInt((VERSION shl 16) or (req.op and 0xFFFF))
            .putInt(req.arg0)
            .putInt(req.arg1)
            .putInt(req.arg2)
            .array()

    private fun putIntLe(dst: ByteArray, offset: Int, value: Int) {
        dst[offset] = (value and 0xFF).toByte()
        dst[offset + 1] = ((value ushr 8) and 0xFF).toByte()
        dst[offset + 2] = ((value ushr 16) and 0xFF).toByte()
        dst[offset + 3] = ((value ushr 24) and 0xFF).toByte()
    }

    fun encodeResponseInto(resp: SerialCtrlResponse, out: ByteArray): ByteArray {
        require(out.size >= FRAME_BYTES) { "Response buffer must be at least $FRAME_BYTES bytes" }
        putIntLe(out, 0, MAGIC)
        putIntLe(out, 4, resp.status)
        putIntLe(out, 8, resp.val0)
        putIntLe(out, 12, resp.val1)
        putIntLe(out, 16, resp.val2)
        return out
    }

    fun encodeResponse(resp: SerialCtrlResponse): ByteArray =
        encodeResponseInto(resp, ByteArray(FRAME_BYTES))

    fun decodeResponse(frame20: ByteArray): SerialCtrlResponse? {
        if (frame20.size != FRAME_BYTES) return null
        val buf = ByteBuffer.wrap(frame20).order(ByteOrder.LITTLE_ENDIAN)
        if (buf.int != MAGIC) return null
        return SerialCtrlResponse(
            status = buf.int,
            val0 = buf.int,
            val1 = buf.int,
            val2 = buf.int,
        )
    }
}

data class SerialCtrlRequest(
    val op: Int,
    val arg0: Int = 0,
    val arg1: Int = 0,
    val arg2: Int = 0,
)

data class SerialCtrlResponse(
    val status: Int,
    val val0: Int = 0,
    val val1: Int = 0,
    val val2: Int = 0,
)

data class DispatchResult(
    val response: SerialCtrlResponse,
    val logMessage: String? = null,
)

interface SerialHardwareOps {
    fun isAttached(): Boolean
    fun setParameters(baudRate: Int, dataBits: Int, stopBitsWin: Int, parityWin: Int)
    fun setBreak(enabled: Boolean)
    fun setDtr(enabled: Boolean)
    fun setRts(enabled: Boolean)
    fun getControlLineBits(): Int
    fun purgeHwBuffers(purgeWrite: Boolean, purgeRead: Boolean)
}

class SerialCtrlDispatcher(
    private val ops: SerialHardwareOps,
    private val usbDebug: Boolean,
    private val onLog: (String) -> Unit,
) {
    private val stateLock = Any()
    private var baudRate: Int = 9600
    private var dataBits: Int = 8
    private var stopBitsWin: Int = SerialCtrlProtocol.STOPBITS_1
    private var parityWin: Int = SerialCtrlProtocol.PARITY_NONE
    private var dtr: Boolean = true
    private var rts: Boolean = true
    private var firstBaudLogged: Boolean = false
    private var breakLoggedOnce: Boolean = false
    private var breakUnsupportedLogged: Boolean = false
    private var purgeUnsupportedLogged: Boolean = false

    fun handle(req: SerialCtrlRequest): SerialCtrlResponse {
        val result = handleDeferred(req)
        result.logMessage?.let(onLog)
        return result.response
    }

    fun handleDeferred(req: SerialCtrlRequest): DispatchResult = synchronized(stateLock) {
        if (!ops.isAttached()) {
            return DispatchResult(SerialCtrlResponse(SerialCtrlProtocol.ERR_ENODEV))
        }
        when (req.op) {
            SerialCtrlProtocol.OP_GET_CONFIG -> DispatchResult(
                SerialCtrlResponse(
                    status = SerialCtrlProtocol.STATUS_OK,
                    val0 = baudRate,
                    val1 = SerialCtrlProtocol.packLineControl(dataBits, stopBitsWin, parityWin),
                ),
            )

            SerialCtrlProtocol.OP_SET_BAUD -> {
                val newBaud = req.arg0
                if (newBaud <= 0) {
                    return DispatchResult(SerialCtrlResponse(SerialCtrlProtocol.ERR_EINVAL))
                }
                try {
                    ops.setParameters(newBaud, dataBits, stopBitsWin, parityWin)
                } catch (e: UnsupportedOperationException) {
                    return DispatchResult(
                        SerialCtrlResponse(SerialCtrlProtocol.ERR_ENOTSUP),
                        "Serial ctrl: unsupported baud=$newBaud (${e.message})",
                    )
                } catch (e: IllegalArgumentException) {
                    return DispatchResult(
                        SerialCtrlResponse(SerialCtrlProtocol.ERR_EINVAL),
                        "Serial ctrl: invalid baud=$newBaud (${e.message})",
                    )
                } catch (e: Exception) {
                    return mapFailure(e, "setBaud($newBaud) failed")
                }
                val log = if (usbDebug || !firstBaudLogged || newBaud != baudRate) {
                    firstBaudLogged = true
                    "Serial ctrl: baud=$newBaud ${formatLine(dataBits, stopBitsWin, parityWin)}"
                } else {
                    null
                }
                baudRate = newBaud
                DispatchResult(SerialCtrlResponse(SerialCtrlProtocol.STATUS_OK), log)
            }

            SerialCtrlProtocol.OP_SET_LINE -> {
                val newBits = req.arg0
                val newStop = req.arg1
                val newParity = req.arg2
                if (newBits !in 5..8 || newStop !in 0..2 || newParity !in 0..4) {
                    return DispatchResult(SerialCtrlResponse(SerialCtrlProtocol.ERR_EINVAL))
                }
                try {
                    ops.setParameters(baudRate, newBits, newStop, newParity)
                } catch (e: UnsupportedOperationException) {
                    return DispatchResult(
                        SerialCtrlResponse(SerialCtrlProtocol.ERR_ENOTSUP),
                        "Serial ctrl: unsupported line ${formatLine(newBits, newStop, newParity)} (${e.message})",
                    )
                } catch (e: IllegalArgumentException) {
                    return DispatchResult(
                        SerialCtrlResponse(SerialCtrlProtocol.ERR_EINVAL),
                        "Serial ctrl: invalid line ${formatLine(newBits, newStop, newParity)} (${e.message})",
                    )
                } catch (e: Exception) {
                    return mapFailure(e, "setLine failed")
                }
                val log = if (usbDebug || newBits != dataBits || newStop != stopBitsWin || newParity != parityWin) {
                    "Serial ctrl: line=${formatLine(newBits, newStop, newParity)} baud=$baudRate"
                } else {
                    null
                }
                dataBits = newBits
                stopBitsWin = newStop
                parityWin = newParity
                DispatchResult(SerialCtrlResponse(SerialCtrlProtocol.STATUS_OK), log)
            }

            SerialCtrlProtocol.OP_SET_BREAK -> {
                val enabled = req.arg0 != 0
                try {
                    ops.setBreak(enabled)
                } catch (e: UnsupportedOperationException) {
                    val log = if (!breakUnsupportedLogged) {
                        breakUnsupportedLogged = true
                        "Serial ctrl: BREAK unsupported (${e.message})"
                    } else {
                        null
                    }
                    return DispatchResult(SerialCtrlResponse(SerialCtrlProtocol.ERR_ENOTSUP), log)
                } catch (e: Exception) {
                    return mapFailure(e, "BREAK($enabled) failed")
                }
                val log = when {
                    usbDebug -> "Serial ctrl: BREAK=${if (enabled) "ON" else "OFF"}"
                    enabled && !breakLoggedOnce -> {
                        breakLoggedOnce = true
                        "Serial ctrl: BREAK active (K-Line init)"
                    }
                    else -> null
                }
                DispatchResult(SerialCtrlResponse(SerialCtrlProtocol.STATUS_OK), log)
            }

            SerialCtrlProtocol.OP_SET_MODEM -> {
                val mask = req.arg0
                val value = req.arg1
                try {
                    if ((mask and SerialCtrlProtocol.MODEM_DTR) != 0) {
                        val nextDtr = (value and SerialCtrlProtocol.MODEM_DTR) != 0
                        ops.setDtr(nextDtr)
                        dtr = nextDtr
                    }
                    if ((mask and SerialCtrlProtocol.MODEM_RTS) != 0) {
                        val nextRts = (value and SerialCtrlProtocol.MODEM_RTS) != 0
                        ops.setRts(nextRts)
                        rts = nextRts
                    }
                } catch (e: UnsupportedOperationException) {
                    val log = if (usbDebug) "Serial ctrl: modem control unsupported (${e.message})" else null
                    return DispatchResult(SerialCtrlResponse(SerialCtrlProtocol.ERR_ENOTSUP), log)
                } catch (e: Exception) {
                    return mapFailure(e, "setModem failed")
                }
                val log = if (usbDebug) "Serial ctrl: modem DTR=$dtr RTS=$rts" else null
                DispatchResult(SerialCtrlResponse(SerialCtrlProtocol.STATUS_OK), log)
            }

            SerialCtrlProtocol.OP_GET_MODEM -> {
                val bits = try {
                    ops.getControlLineBits()
                } catch (_: UnsupportedOperationException) {
                    (if (dtr) SerialCtrlProtocol.MODEM_DTR else 0) or
                        (if (rts) SerialCtrlProtocol.MODEM_RTS else 0)
                } catch (e: Exception) {
                    return mapFailure(e, "getModem failed", logAlways = false)
                }
                DispatchResult(SerialCtrlResponse(SerialCtrlProtocol.STATUS_OK, val0 = bits))
            }

            SerialCtrlProtocol.OP_PURGE -> {
                val purgeWrite = (req.arg0 and (SerialCtrlProtocol.PURGE_TXABORT or SerialCtrlProtocol.PURGE_TXCLEAR)) != 0
                val purgeRead = (req.arg0 and (SerialCtrlProtocol.PURGE_RXABORT or SerialCtrlProtocol.PURGE_RXCLEAR)) != 0
                if (purgeWrite || purgeRead) {
                    try {
                        ops.purgeHwBuffers(purgeWrite, purgeRead)
                    } catch (e: UnsupportedOperationException) {
                        val log = if (usbDebug && !purgeUnsupportedLogged) {
                            purgeUnsupportedLogged = true
                            "Serial ctrl: HW purge unsupported (${e.message})"
                        } else {
                            null
                        }
                        return DispatchResult(SerialCtrlResponse(SerialCtrlProtocol.STATUS_OK), log)
                    } catch (e: Exception) {
                        return mapFailure(e, "purge failed")
                    }
                }
                DispatchResult(SerialCtrlResponse(SerialCtrlProtocol.STATUS_OK))
            }

            else -> DispatchResult(SerialCtrlResponse(SerialCtrlProtocol.ERR_ENOTSUP))
        }
    }

    private fun mapFailure(e: Exception, label: String, logAlways: Boolean = true): DispatchResult {
        if (e is IllegalStateException && !ops.isAttached()) {
            return DispatchResult(SerialCtrlResponse(SerialCtrlProtocol.ERR_ENODEV))
        }
        val msg = if (logAlways || usbDebug) "Serial ctrl: $label: ${e.message}" else null
        return DispatchResult(SerialCtrlResponse(SerialCtrlProtocol.ERR_EIO), msg)
    }

    private fun formatLine(bits: Int, stopWin: Int, parityWin: Int): String {
        val parityChar = when (parityWin) {
            SerialCtrlProtocol.PARITY_ODD -> 'O'
            SerialCtrlProtocol.PARITY_EVEN -> 'E'
            SerialCtrlProtocol.PARITY_MARK -> 'M'
            SerialCtrlProtocol.PARITY_SPACE -> 'S'
            else -> 'N'
        }
        val stopStr = when (stopWin) {
            SerialCtrlProtocol.STOPBITS_1_5 -> "1.5"
            SerialCtrlProtocol.STOPBITS_2 -> "2"
            else -> "1"
        }
        return "${bits}${parityChar}${stopStr}"
    }
}
