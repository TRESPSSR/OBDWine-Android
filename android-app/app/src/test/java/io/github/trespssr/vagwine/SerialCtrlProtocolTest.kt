package io.github.trespssr.vagwine

import io.github.trespssr.vagwine.usb.SerialCtrlDispatcher
import io.github.trespssr.vagwine.usb.SerialCtrlProtocol
import io.github.trespssr.vagwine.usb.SerialCtrlRequest
import io.github.trespssr.vagwine.usb.SerialCtrlResponse
import io.github.trespssr.vagwine.usb.SerialHardwareOps
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class SerialCtrlProtocolTest {
    private class FakeSerialHardwareOps : SerialHardwareOps {
        var attached = true
        var lastParams: List<Int>? = null
        val breakEvents = mutableListOf<Boolean>()
        val dtrEvents = mutableListOf<Boolean>()
        val rtsEvents = mutableListOf<Boolean>()
        var modemBits = SerialCtrlProtocol.MODEM_DTR or SerialCtrlProtocol.MODEM_RTS or SerialCtrlProtocol.MODEM_CTS
        var throwUnsupportedOnBaud: Int? = null
        var throwUnsupportedOnModemGet = false
        var throwUnsupportedOnPurge = false
        val purgeEvents = mutableListOf<Pair<Boolean, Boolean>>()

        override fun isAttached(): Boolean = attached

        override fun setParameters(baudRate: Int, dataBits: Int, stopBitsWin: Int, parityWin: Int) {
            if (throwUnsupportedOnBaud == baudRate) {
                throw UnsupportedOperationException("Baud rate too low")
            }
            lastParams = listOf(baudRate, dataBits, stopBitsWin, parityWin)
        }

        override fun setBreak(enabled: Boolean) {
            breakEvents += enabled
        }

        override fun setDtr(enabled: Boolean) {
            dtrEvents += enabled
        }

        override fun setRts(enabled: Boolean) {
            rtsEvents += enabled
        }

        override fun getControlLineBits(): Int {
            if (throwUnsupportedOnModemGet) throw UnsupportedOperationException("unsupported")
            return modemBits
        }

        override fun purgeHwBuffers(purgeWrite: Boolean, purgeRead: Boolean) {
            if (throwUnsupportedOnPurge) throw UnsupportedOperationException("no hw purge")
            purgeEvents += purgeWrite to purgeRead
        }
    }

    @Test
    fun `frame encode decode round trips little endian and rejects invalid headers`() {
        val req = SerialCtrlRequest(
            op = SerialCtrlProtocol.OP_SET_LINE,
            arg0 = 8,
            arg1 = SerialCtrlProtocol.STOPBITS_2,
            arg2 = SerialCtrlProtocol.PARITY_EVEN,
        )
        val rawReq = SerialCtrlProtocol.encodeRequest(req)
        assertEquals(SerialCtrlProtocol.FRAME_BYTES, rawReq.size)
        assertEquals(0x4C, rawReq[0].toInt() and 0xFF) // 'L'
        assertEquals(0x54, rawReq[1].toInt() and 0xFF) // 'T'
        assertEquals(0x43, rawReq[2].toInt() and 0xFF) // 'C'
        assertEquals(0x53, rawReq[3].toInt() and 0xFF) // 'S'
        assertEquals(req, SerialCtrlProtocol.decodeRequest(rawReq))

        val badMagic = rawReq.copyOf().also { it[0] = 0 }
        assertNull(SerialCtrlProtocol.decodeRequest(badMagic))

        val badVersion = rawReq.copyOf().also { it[6] = 2 }
        assertNull(SerialCtrlProtocol.decodeRequest(badVersion))

        assertNull(SerialCtrlProtocol.decodeRequest(ByteArray(19)))

        val resp = SerialCtrlResponse(SerialCtrlProtocol.STATUS_OK, 10400, 0x00020207, 0)
        val rawResp = SerialCtrlProtocol.encodeResponse(resp)
        assertEquals(resp, SerialCtrlProtocol.decodeResponse(rawResp))
        assertNull(SerialCtrlProtocol.decodeResponse(rawResp.copyOf().also { it[3] = 0 }))
    }

    @Test
    fun `baud line break modem and purge dispatch accurately`() {
        val ops = FakeSerialHardwareOps()
        val logs = mutableListOf<String>()
        val dispatcher = SerialCtrlDispatcher(ops, usbDebug = false, onLog = { logs += it })

        // Default config 9600 8N1
        val initCfg = dispatcher.handle(SerialCtrlRequest(SerialCtrlProtocol.OP_GET_CONFIG))
        assertEquals(SerialCtrlProtocol.STATUS_OK, initCfg.status)
        assertEquals(9600, initCfg.val0)
        assertEquals(SerialCtrlProtocol.packLineControl(8, SerialCtrlProtocol.STOPBITS_1, SerialCtrlProtocol.PARITY_NONE), initCfg.val1)

        // K-Line 10400 baud persisted
        val setBaud = dispatcher.handle(SerialCtrlRequest(SerialCtrlProtocol.OP_SET_BAUD, 10400))
        assertEquals(SerialCtrlProtocol.STATUS_OK, setBaud.status)
        assertEquals(listOf(10400, 8, 0, 0), ops.lastParams)
        assertEquals(10400, dispatcher.handle(SerialCtrlRequest(SerialCtrlProtocol.OP_GET_CONFIG)).val0)

        // Line control update keeps 10400 baud
        val setLine = dispatcher.handle(
            SerialCtrlRequest(
                SerialCtrlProtocol.OP_SET_LINE,
                7,
                SerialCtrlProtocol.STOPBITS_2,
                SerialCtrlProtocol.PARITY_EVEN,
            ),
        )
        assertEquals(SerialCtrlProtocol.STATUS_OK, setLine.status)
        assertEquals(listOf(10400, 7, SerialCtrlProtocol.STOPBITS_2, SerialCtrlProtocol.PARITY_EVEN), ops.lastParams)
        val updatedCfg = dispatcher.handle(SerialCtrlRequest(SerialCtrlProtocol.OP_GET_CONFIG))
        assertEquals(10400, updatedCfg.val0)
        assertEquals(SerialCtrlProtocol.packLineControl(7, SerialCtrlProtocol.STOPBITS_2, SerialCtrlProtocol.PARITY_EVEN), updatedCfg.val1)

        // KWP2000 Fast Init break toggle sequence
        assertEquals(SerialCtrlProtocol.STATUS_OK, dispatcher.handle(SerialCtrlRequest(SerialCtrlProtocol.OP_SET_BREAK, 1)).status)
        assertEquals(SerialCtrlProtocol.STATUS_OK, dispatcher.handle(SerialCtrlRequest(SerialCtrlProtocol.OP_SET_BREAK, 0)).status)
        assertEquals(listOf(true, false), ops.breakEvents)

        // Masked modem control changes only masked line
        assertEquals(
            SerialCtrlProtocol.STATUS_OK,
            dispatcher.handle(SerialCtrlRequest(SerialCtrlProtocol.OP_SET_MODEM, SerialCtrlProtocol.MODEM_DTR, 0)).status,
        )
        assertEquals(listOf(false), ops.dtrEvents)
        assertEquals(emptyList<Boolean>(), ops.rtsEvents)
        assertEquals(
            SerialCtrlProtocol.STATUS_OK,
            dispatcher.handle(
                SerialCtrlRequest(
                    SerialCtrlProtocol.OP_SET_MODEM,
                    SerialCtrlProtocol.MODEM_RTS,
                    SerialCtrlProtocol.MODEM_RTS,
                ),
            ).status,
        )
        assertEquals(listOf(true), ops.rtsEvents)

        // Modem status query + unsupported fallback
        val modemResp = dispatcher.handle(SerialCtrlRequest(SerialCtrlProtocol.OP_GET_MODEM))
        assertEquals(SerialCtrlProtocol.STATUS_OK, modemResp.status)
        assertEquals(ops.modemBits, modemResp.val0)

        ops.throwUnsupportedOnModemGet = true
        val fallbackModem = dispatcher.handle(SerialCtrlRequest(SerialCtrlProtocol.OP_GET_MODEM))
        assertEquals(SerialCtrlProtocol.STATUS_OK, fallbackModem.status)
        assertEquals(SerialCtrlProtocol.MODEM_RTS, fallbackModem.val0) // DTR was cleared, RTS is true

        // Purge mapping + unsupported driver tolerance (CH34x / CDC-ACM)
        assertEquals(
            SerialCtrlProtocol.STATUS_OK,
            dispatcher.handle(
                SerialCtrlRequest(
                    SerialCtrlProtocol.OP_PURGE,
                    SerialCtrlProtocol.PURGE_TXCLEAR or SerialCtrlProtocol.PURGE_RXCLEAR,
                ),
            ).status,
        )
        assertEquals(listOf(true to true), ops.purgeEvents)

        ops.throwUnsupportedOnPurge = true
        assertEquals(
            SerialCtrlProtocol.STATUS_OK,
            dispatcher.handle(SerialCtrlRequest(SerialCtrlProtocol.OP_PURGE, SerialCtrlProtocol.PURGE_RXABORT)).status,
        )
        assertNotNull(logs.firstOrNull { it.contains("10400") })
    }

    @Test
    fun `unsupported baud preserves previous rate and detached device returns ENODEV`() {
        val ops = FakeSerialHardwareOps()
        val dispatcher = SerialCtrlDispatcher(ops, usbDebug = false, onLog = {})
        assertEquals(SerialCtrlProtocol.STATUS_OK, dispatcher.handle(SerialCtrlRequest(SerialCtrlProtocol.OP_SET_BAUD, 10400)).status)

        ops.throwUnsupportedOnBaud = 5
        val errResp = dispatcher.handle(SerialCtrlRequest(SerialCtrlProtocol.OP_SET_BAUD, 5))
        assertEquals(SerialCtrlProtocol.ERR_ENOTSUP, errResp.status)
        assertEquals(10400, dispatcher.handle(SerialCtrlRequest(SerialCtrlProtocol.OP_GET_CONFIG)).val0)

        ops.attached = false
        for (op in listOf(
            SerialCtrlProtocol.OP_GET_CONFIG,
            SerialCtrlProtocol.OP_SET_BAUD,
            SerialCtrlProtocol.OP_SET_LINE,
            SerialCtrlProtocol.OP_SET_BREAK,
            SerialCtrlProtocol.OP_SET_MODEM,
            SerialCtrlProtocol.OP_GET_MODEM,
            SerialCtrlProtocol.OP_PURGE,
        )) {
            assertEquals(SerialCtrlProtocol.ERR_ENODEV, dispatcher.handle(SerialCtrlRequest(op, 9600)).status)
        }
    }

    @Test
    fun `purge dispatches directional tx rx flags skips zero mask and maps IO error`() {
        val ops = FakeSerialHardwareOps()
        val dispatcher = SerialCtrlDispatcher(ops, usbDebug = false, onLog = {})

        assertEquals(
            SerialCtrlProtocol.STATUS_OK,
            dispatcher.handle(SerialCtrlRequest(SerialCtrlProtocol.OP_PURGE, 0)).status,
        )
        assertEquals(emptyList<Pair<Boolean, Boolean>>(), ops.purgeEvents)

        assertEquals(
            SerialCtrlProtocol.STATUS_OK,
            dispatcher.handle(SerialCtrlRequest(SerialCtrlProtocol.OP_PURGE, SerialCtrlProtocol.PURGE_TXCLEAR)).status,
        )
        assertEquals(
            SerialCtrlProtocol.STATUS_OK,
            dispatcher.handle(SerialCtrlRequest(SerialCtrlProtocol.OP_PURGE, SerialCtrlProtocol.PURGE_RXCLEAR)).status,
        )
        assertEquals(
            SerialCtrlProtocol.STATUS_OK,
            dispatcher.handle(SerialCtrlRequest(SerialCtrlProtocol.OP_PURGE, SerialCtrlProtocol.PURGE_TXABORT)).status,
        )
        assertEquals(
            SerialCtrlProtocol.STATUS_OK,
            dispatcher.handle(SerialCtrlRequest(SerialCtrlProtocol.OP_PURGE, SerialCtrlProtocol.PURGE_RXABORT)).status,
        )
        assertEquals(
            listOf(true to false, false to true, true to false, false to true),
            ops.purgeEvents,
        )

        val failingOps = object : SerialHardwareOps {
            override fun isAttached(): Boolean = true
            override fun setParameters(baudRate: Int, dataBits: Int, stopBitsWin: Int, parityWin: Int) = Unit
            override fun setBreak(enabled: Boolean) = Unit
            override fun setDtr(enabled: Boolean) = Unit
            override fun setRts(enabled: Boolean) = Unit
            override fun getControlLineBits(): Int = 0
            override fun purgeHwBuffers(purgeWrite: Boolean, purgeRead: Boolean) {
                throw java.io.IOException("USB purge failed")
            }
        }
        val failingDispatcher = SerialCtrlDispatcher(failingOps, usbDebug = false, onLog = {})
        assertEquals(
            SerialCtrlProtocol.ERR_EIO,
            failingDispatcher.handle(
                SerialCtrlRequest(SerialCtrlProtocol.OP_PURGE, SerialCtrlProtocol.PURGE_RXCLEAR),
            ).status,
        )
    }
}
