package io.github.trespssr.vagwine

import io.github.trespssr.vagwine.usb.CoalescerHardwareOps
import io.github.trespssr.vagwine.usb.FtdiPtyUsbTransport
import io.github.trespssr.vagwine.usb.KlineFastInitCoalescer
import io.github.trespssr.vagwine.usb.MonotonicClock
import io.github.trespssr.vagwine.usb.NativePty
import io.github.trespssr.vagwine.usb.SerialCtrlDispatcher
import io.github.trespssr.vagwine.usb.SerialCtrlProtocol
import io.github.trespssr.vagwine.usb.SerialCtrlRequest
import io.github.trespssr.vagwine.usb.SerialCtrlResponse
import io.github.trespssr.vagwine.usb.SerialHardwareOps
import io.github.trespssr.vagwine.usb.WriteAttemptResult
import io.github.trespssr.vagwine.usb.WriteOutcome
import java.io.IOException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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

    @Test
    fun `handleDeferred returns logMessage without invoking callback and respects break modes`() {
        val ops = FakeSerialHardwareOps()
        val cbLogs = mutableListOf<String>()
        val normal = SerialCtrlDispatcher(ops, usbDebug = false, onLog = { cbLogs += it })

        val baud1 = normal.handleDeferred(SerialCtrlRequest(SerialCtrlProtocol.OP_SET_BAUD, 9600))
        assertEquals(SerialCtrlProtocol.STATUS_OK, baud1.response.status)
        assertNotNull(baud1.logMessage)
        assertTrue(cbLogs.isEmpty())

        val baudRepeat = normal.handleDeferred(SerialCtrlRequest(SerialCtrlProtocol.OP_SET_BAUD, 9600))
        assertNull(baudRepeat.logMessage)

        val breakOn1 = normal.handleDeferred(SerialCtrlRequest(SerialCtrlProtocol.OP_SET_BREAK, 42))
        assertEquals(SerialCtrlProtocol.STATUS_OK, breakOn1.response.status)
        assertNotNull(breakOn1.logMessage)
        assertTrue(cbLogs.isEmpty())
        assertEquals(listOf(true), ops.breakEvents)

        val breakOn2 = normal.handleDeferred(SerialCtrlRequest(SerialCtrlProtocol.OP_SET_BREAK, 1))
        assertNull(breakOn2.logMessage)
        val breakOff = normal.handleDeferred(SerialCtrlRequest(SerialCtrlProtocol.OP_SET_BREAK, 0))
        assertNull(breakOff.logMessage)

        val debugLogs = mutableListOf<String>()
        val debug = SerialCtrlDispatcher(ops, usbDebug = true, onLog = { debugLogs += it })
        assertTrue(debug.handleDeferred(SerialCtrlRequest(SerialCtrlProtocol.OP_SET_BREAK, 1)).logMessage!!.contains("ON"))
        assertTrue(debug.handleDeferred(SerialCtrlRequest(SerialCtrlProtocol.OP_SET_BREAK, 0)).logMessage!!.contains("OFF"))
        assertTrue(debugLogs.isEmpty())

        val noBreakOps = object : SerialHardwareOps {
            override fun isAttached(): Boolean = true
            override fun setParameters(baudRate: Int, dataBits: Int, stopBitsWin: Int, parityWin: Int) = Unit
            override fun setBreak(enabled: Boolean) = throw UnsupportedOperationException("no break")
            override fun setDtr(enabled: Boolean) = Unit
            override fun setRts(enabled: Boolean) = Unit
            override fun getControlLineBits(): Int = 0
            override fun purgeHwBuffers(purgeWrite: Boolean, purgeRead: Boolean) = Unit
        }
        val noBreak = SerialCtrlDispatcher(noBreakOps, usbDebug = false, onLog = {})
        val firstErr = noBreak.handleDeferred(SerialCtrlRequest(SerialCtrlProtocol.OP_SET_BREAK, 1))
        assertEquals(SerialCtrlProtocol.ERR_ENOTSUP, firstErr.response.status)
        assertNotNull(firstErr.logMessage)
        val secondErr = noBreak.handleDeferred(SerialCtrlRequest(SerialCtrlProtocol.OP_SET_BREAK, 1))
        assertEquals(SerialCtrlProtocol.ERR_ENOTSUP, secondErr.response.status)
        assertNull(secondErr.logMessage)
    }

    @Test
    fun `concurrent detach IllegalStateException maps to ENODEV across all ops`() {
        var attached = true
        val flipAndThrow: () -> Nothing = {
            attached = false
            throw IllegalStateException("USB serial device detached")
        }
        val ops = object : SerialHardwareOps {
            override fun isAttached(): Boolean = attached
            override fun setParameters(baudRate: Int, dataBits: Int, stopBitsWin: Int, parityWin: Int) = flipAndThrow()
            override fun setBreak(enabled: Boolean) = flipAndThrow()
            override fun setDtr(enabled: Boolean) = flipAndThrow()
            override fun setRts(enabled: Boolean) = flipAndThrow()
            override fun getControlLineBits(): Int = flipAndThrow()
            override fun purgeHwBuffers(purgeWrite: Boolean, purgeRead: Boolean) = flipAndThrow()
        }
        val requests = listOf(
            SerialCtrlRequest(SerialCtrlProtocol.OP_SET_BAUD, 10400),
            SerialCtrlRequest(SerialCtrlProtocol.OP_SET_LINE, 7, SerialCtrlProtocol.STOPBITS_2, SerialCtrlProtocol.PARITY_EVEN),
            SerialCtrlRequest(SerialCtrlProtocol.OP_SET_BREAK, 1),
            SerialCtrlRequest(SerialCtrlProtocol.OP_SET_MODEM, SerialCtrlProtocol.MODEM_DTR, 0),
            SerialCtrlRequest(SerialCtrlProtocol.OP_SET_MODEM, SerialCtrlProtocol.MODEM_RTS, 0),
            SerialCtrlRequest(SerialCtrlProtocol.OP_GET_MODEM),
            SerialCtrlRequest(SerialCtrlProtocol.OP_PURGE, SerialCtrlProtocol.PURGE_RXCLEAR),
        )
        for (req in requests) {
            attached = true
            val dispatcher = SerialCtrlDispatcher(ops, usbDebug = true, onLog = {})
            val result = dispatcher.handleDeferred(req)
            assertEquals("Expected ENODEV for op=${req.op}", SerialCtrlProtocol.ERR_ENODEV, result.response.status)
            assertNull(result.logMessage)
            attached = true
            val cfg = dispatcher.handleDeferred(SerialCtrlRequest(SerialCtrlProtocol.OP_GET_CONFIG)).response
            assertEquals(9600, cfg.val0)
            assertEquals(
                SerialCtrlProtocol.packLineControl(8, SerialCtrlProtocol.STOPBITS_1, SerialCtrlProtocol.PARITY_NONE),
                cfg.val1,
            )
        }

        val attachedIseOps = object : SerialHardwareOps {
            override fun isAttached(): Boolean = true
            override fun setParameters(baudRate: Int, dataBits: Int, stopBitsWin: Int, parityWin: Int) = Unit
            override fun setBreak(enabled: Boolean) = throw IllegalStateException("internal error")
            override fun setDtr(enabled: Boolean) = Unit
            override fun setRts(enabled: Boolean) = Unit
            override fun getControlLineBits(): Int = 0
            override fun purgeHwBuffers(purgeWrite: Boolean, purgeRead: Boolean) = Unit
        }
        val iseResult = SerialCtrlDispatcher(attachedIseOps, usbDebug = false, onLog = {})
            .handleDeferred(SerialCtrlRequest(SerialCtrlProtocol.OP_SET_BREAK, 1))
        assertEquals(SerialCtrlProtocol.ERR_EIO, iseResult.response.status)
        assertNotNull(iseResult.logMessage)
    }

    @Test
    fun `validation bounds error matrix and reused response buffer behave accurately`() {
        val ops = FakeSerialHardwareOps()
        val dispatcher = SerialCtrlDispatcher(ops, usbDebug = false, onLog = {})

        assertEquals(SerialCtrlProtocol.ERR_EINVAL, dispatcher.handle(SerialCtrlRequest(SerialCtrlProtocol.OP_SET_BAUD, 0)).status)
        assertEquals(SerialCtrlProtocol.ERR_EINVAL, dispatcher.handle(SerialCtrlRequest(SerialCtrlProtocol.OP_SET_BAUD, -9600)).status)

        for (badReq in listOf(
            SerialCtrlRequest(SerialCtrlProtocol.OP_SET_LINE, 4, SerialCtrlProtocol.STOPBITS_1, SerialCtrlProtocol.PARITY_NONE),
            SerialCtrlRequest(SerialCtrlProtocol.OP_SET_LINE, 9, SerialCtrlProtocol.STOPBITS_1, SerialCtrlProtocol.PARITY_NONE),
            SerialCtrlRequest(SerialCtrlProtocol.OP_SET_LINE, 8, -1, SerialCtrlProtocol.PARITY_NONE),
            SerialCtrlRequest(SerialCtrlProtocol.OP_SET_LINE, 8, 3, SerialCtrlProtocol.PARITY_NONE),
            SerialCtrlRequest(SerialCtrlProtocol.OP_SET_LINE, 8, SerialCtrlProtocol.STOPBITS_1, -1),
            SerialCtrlRequest(SerialCtrlProtocol.OP_SET_LINE, 8, SerialCtrlProtocol.STOPBITS_1, 5),
        )) {
            assertEquals(SerialCtrlProtocol.ERR_EINVAL, dispatcher.handle(badReq).status)
        }

        assertEquals(
            SerialCtrlProtocol.STATUS_OK,
            dispatcher.handle(SerialCtrlRequest(SerialCtrlProtocol.OP_SET_LINE, 7, SerialCtrlProtocol.STOPBITS_1_5, SerialCtrlProtocol.PARITY_MARK)).status,
        )
        assertEquals(
            SerialCtrlProtocol.STATUS_OK,
            dispatcher.handle(SerialCtrlRequest(SerialCtrlProtocol.OP_SET_LINE, 8, SerialCtrlProtocol.STOPBITS_1, SerialCtrlProtocol.PARITY_SPACE)).status,
        )
        assertEquals(SerialCtrlProtocol.ERR_ENOTSUP, dispatcher.handle(SerialCtrlRequest(999)).status)
        assertNull(SerialCtrlProtocol.decodeRequest(ByteArray(21)))
        assertNull(SerialCtrlProtocol.decodeResponse(ByteArray(21)))

        val allModemBits = SerialCtrlProtocol.MODEM_DTR or SerialCtrlProtocol.MODEM_RTS or
            SerialCtrlProtocol.MODEM_CTS or SerialCtrlProtocol.MODEM_DSR or
            SerialCtrlProtocol.MODEM_RI or SerialCtrlProtocol.MODEM_CD
        ops.modemBits = allModemBits
        assertEquals(allModemBits, dispatcher.handle(SerialCtrlRequest(SerialCtrlProtocol.OP_GET_MODEM)).val0)

        assertEquals(SerialCtrlProtocol.STATUS_OK, dispatcher.handle(SerialCtrlRequest(SerialCtrlProtocol.OP_SET_MODEM, 0, 0)).status)
        assertTrue(ops.dtrEvents.isEmpty() && ops.rtsEvents.isEmpty())

        val partialOps = object : SerialHardwareOps {
            var dtrState = true
            var rtsState = true
            override fun isAttached(): Boolean = true
            override fun setParameters(baudRate: Int, dataBits: Int, stopBitsWin: Int, parityWin: Int) {
                if (baudRate == 123) throw IllegalArgumentException("bad baud")
                throw IOException("usb error")
            }
            override fun setBreak(enabled: Boolean) = throw IOException("break io")
            override fun setDtr(enabled: Boolean) { dtrState = enabled }
            override fun setRts(enabled: Boolean) = throw IOException("rts io")
            override fun getControlLineBits(): Int = throw IOException("modem io")
            override fun purgeHwBuffers(purgeWrite: Boolean, purgeRead: Boolean) = Unit
        }
        val partialDispatcher = SerialCtrlDispatcher(partialOps, usbDebug = false, onLog = {})
        assertEquals(SerialCtrlProtocol.ERR_EINVAL, partialDispatcher.handle(SerialCtrlRequest(SerialCtrlProtocol.OP_SET_BAUD, 123)).status)
        assertEquals(SerialCtrlProtocol.ERR_EIO, partialDispatcher.handle(SerialCtrlRequest(SerialCtrlProtocol.OP_SET_BAUD, 10400)).status)
        assertEquals(SerialCtrlProtocol.ERR_EIO, partialDispatcher.handle(SerialCtrlRequest(SerialCtrlProtocol.OP_SET_BREAK, 1)).status)
        assertEquals(
            SerialCtrlProtocol.ERR_EIO,
            partialDispatcher.handle(SerialCtrlRequest(SerialCtrlProtocol.OP_SET_MODEM, SerialCtrlProtocol.MODEM_DTR or SerialCtrlProtocol.MODEM_RTS, 0)).status,
        )
        assertFalse(partialOps.dtrState)
        assertTrue(partialOps.rtsState)
        assertEquals(SerialCtrlProtocol.ERR_EIO, partialDispatcher.handle(SerialCtrlRequest(SerialCtrlProtocol.OP_GET_MODEM)).status)

        val reusable = ByteArray(SerialCtrlProtocol.FRAME_BYTES)
        val r1 = SerialCtrlResponse(SerialCtrlProtocol.STATUS_OK, 10400, 0x00020107, 0x1234)
        SerialCtrlProtocol.encodeResponseInto(r1, reusable)
        assertArrayEquals(SerialCtrlProtocol.encodeResponse(r1), reusable)
        val r2 = SerialCtrlResponse(SerialCtrlProtocol.ERR_ENODEV)
        SerialCtrlProtocol.encodeResponseInto(r2, reusable)
        assertArrayEquals(SerialCtrlProtocol.encodeResponse(r2), reusable)
    }

    @Test
    fun `hw tx purge policy post purge rx drop guard and jvm timer slack fallback work`() {
        assertFalse(FtdiPtyUsbTransport.shouldPurgeHardwareTx(purgeWrite = true, txDirtySincePurge = false))
        assertTrue(FtdiPtyUsbTransport.shouldPurgeHardwareTx(purgeWrite = true, txDirtySincePurge = true))
        assertFalse(FtdiPtyUsbTransport.shouldPurgeHardwareTx(purgeWrite = false, txDirtySincePurge = true))
        assertFalse(FtdiPtyUsbTransport.shouldPurgeHardwareTx(purgeWrite = false, txDirtySincePurge = false))

        assertTrue(FtdiPtyUsbTransport.shouldDropRxAfterPurge(readDoneNs = 200L, purgeInFlight = true, rxPurgeCompletedNs = 100L))
        assertTrue(FtdiPtyUsbTransport.shouldDropRxAfterPurge(readDoneNs = 99L, purgeInFlight = false, rxPurgeCompletedNs = 100L))
        assertFalse(FtdiPtyUsbTransport.shouldDropRxAfterPurge(readDoneNs = 100L, purgeInFlight = false, rxPurgeCompletedNs = 100L))
        assertFalse(FtdiPtyUsbTransport.shouldDropRxAfterPurge(readDoneNs = 101L, purgeInFlight = false, rxPurgeCompletedNs = 100L))

        val beforeWrap = Long.MAX_VALUE - 5L
        val afterWrap = beforeWrap + 15L // wraps past Long.MAX_VALUE
        assertFalse(FtdiPtyUsbTransport.shouldDropRxAfterPurge(readDoneNs = afterWrap, purgeInFlight = false, rxPurgeCompletedNs = beforeWrap))
        assertTrue(FtdiPtyUsbTransport.shouldDropRxAfterPurge(readDoneNs = beforeWrap, purgeInFlight = false, rxPurgeCompletedNs = afterWrap))

        assertEquals(-1, NativePty.setTimerSlackNs(1L))
        assertEquals(-1L, NativePty.getTimerSlackNs())
    }

    @Test
    fun `dispatcher dedups redundant params without aborting coalescer and keeps modem calls`() {
        var nowNs = 100_000_000L
        val clock = object : MonotonicClock {
            override fun nowNs(): Long = nowNs
            override fun sleepUntilNs(targetNs: Long, spinThresholdNs: Long): Int {
                if (targetNs > nowNs) nowNs = targetNs
                return 0
            }
        }
        val order = mutableListOf<String>()
        var failNextParams = false
        var paramCalls = 0
        var rtsCalls = 0
        var dtrCalls = 0

        val hwOps = object : SerialHardwareOps {
            override fun isAttached(): Boolean = true
            override fun setParameters(baudRate: Int, dataBits: Int, stopBitsWin: Int, parityWin: Int) {
                if (failNextParams) {
                    failNextParams = false
                    throw IOException("split param failure")
                }
                paramCalls++
                order += "setParams($baudRate,$dataBits,$stopBitsWin,$parityWin)"
            }
            override fun setBreak(enabled: Boolean) {
                order += if (enabled) "break_on" else "break_off"
            }
            override fun setDtr(enabled: Boolean) {
                dtrCalls++
                order += "dtr($enabled)"
            }
            override fun setRts(enabled: Boolean) {
                rtsCalls++
                order += "rts($enabled)"
            }
            override fun getControlLineBits(): Int = 0
            override fun purgeHwBuffers(purgeWrite: Boolean, purgeRead: Boolean) {
                order += "purge($purgeWrite,$purgeRead)"
            }
            override fun flushPtyOnly(flushTx: Boolean, flushRx: Boolean) {
                order += "flushPty($flushTx,$flushRx)"
            }
        }
        val coalescerOps = object : CoalescerHardwareOps {
            override fun isAttached(): Boolean = true
            override fun onActivity() = Unit
            override fun setBreak(enabled: Boolean) = hwOps.setBreak(enabled)
            override fun beginRxPurgeGate() { order += "begin_rx_gate" }
            override fun completeRxPurge() { order += "complete_rx_purge" }
            override fun endRxPurgeGate() { order += "end_rx_gate" }
            override fun flushPtyOnly(flushTx: Boolean, flushRx: Boolean) = hwOps.flushPtyOnly(flushTx, flushRx)
            override fun writeFrame(packet: ByteArray): WriteAttemptResult {
                order += "write(${packet.size})"
                return WriteAttemptResult(WriteOutcome.OK)
            }
        }
        val coalescer = KlineFastInitCoalescer(coalescerOps, clock)
        val dispatcher = SerialCtrlDispatcher(
            ops = hwOps,
            usbDebug = false,
            onLog = {},
            coalescer = coalescer,
            initialHwParams = SerialCtrlDispatcher.AppliedParams(
                9600,
                8,
                SerialCtrlProtocol.STOPBITS_1,
                SerialCtrlProtocol.PARITY_NONE,
            ),
        )

        // Initial redundant 9600 skips hardware setParameters but still emits firstBaudLogged.
        val initBaud = dispatcher.handleDeferred(SerialCtrlRequest(SerialCtrlProtocol.OP_SET_BAUD, 9600))
        assertEquals(SerialCtrlProtocol.STATUS_OK, initBaud.response.status)
        assertNotNull(initBaud.logMessage)
        assertEquals(0, paramCalls)

        // Switch to 10400 -> real hardware call.
        assertEquals(SerialCtrlProtocol.STATUS_OK, dispatcher.handle(SerialCtrlRequest(SerialCtrlProtocol.OP_SET_BAUD, 10400)).status)
        assertEquals(1, paramCalls)

        // Arm DEFERRED_BREAK_ON; redundant SET_BAUD 10400, SET_LINE 8N1, and unchanged RTS=true do NOT abort.
        assertEquals(SerialCtrlProtocol.STATUS_OK, dispatcher.handle(SerialCtrlRequest(SerialCtrlProtocol.OP_SET_BREAK, 1)).status)
        assertEquals(SerialCtrlProtocol.STATUS_OK, dispatcher.handle(SerialCtrlRequest(SerialCtrlProtocol.OP_SET_BAUD, 10400)).status)
        assertEquals(
            SerialCtrlProtocol.STATUS_OK,
            dispatcher.handle(
                SerialCtrlRequest(SerialCtrlProtocol.OP_SET_LINE, 8, SerialCtrlProtocol.STOPBITS_1, SerialCtrlProtocol.PARITY_NONE),
            ).status,
        )
        assertEquals(
            SerialCtrlProtocol.STATUS_OK,
            dispatcher.handle(
                SerialCtrlRequest(SerialCtrlProtocol.OP_SET_MODEM, SerialCtrlProtocol.MODEM_RTS, SerialCtrlProtocol.MODEM_RTS),
            ).status,
        )
        assertEquals(1, paramCalls)
        assertEquals(1, rtsCalls)
        assertNotNull(coalescer.nextTimerDeadlineNs())
        assertTrue(order.none { it == "break_on" })

        // Real param change during DEFERRED_BREAK_ON applies setParameters BEFORE promoting break_on.
        order.clear()
        assertEquals(SerialCtrlProtocol.STATUS_OK, dispatcher.handle(SerialCtrlRequest(SerialCtrlProtocol.OP_SET_BAUD, 9600)).status)
        assertEquals(listOf("setParams(9600,8,0,0)", "break_on"), order)

        // Real param change during PASSTHROUGH_LONG_BREAK re-asserts break_on after setParameters.
        order.clear()
        assertEquals(SerialCtrlProtocol.STATUS_OK, dispatcher.handle(SerialCtrlRequest(SerialCtrlProtocol.OP_SET_BAUD, 10400)).status)
        assertEquals(listOf("setParams(10400,8,0,0)", "break_on"), order)

        // Move through PENDING_SHIFTED_BREAK_OFF -> real param change flushes break_off before setParameters.
        order.clear()
        nowNs += 100_000_000L
        assertEquals(SerialCtrlProtocol.STATUS_OK, dispatcher.handle(SerialCtrlRequest(SerialCtrlProtocol.OP_SET_BREAK, 0)).status)
        assertEquals(SerialCtrlProtocol.STATUS_OK, dispatcher.handle(SerialCtrlRequest(SerialCtrlProtocol.OP_SET_BAUD, 9600)).status)
        assertEquals(listOf("break_off", "setParams(9600,8,0,0)"), order)

        // Failed setParameters invalidates hwParamsApplied so retrying 9600 calls setParameters again.
        failNextParams = true
        assertEquals(SerialCtrlProtocol.ERR_EIO, dispatcher.handle(SerialCtrlRequest(SerialCtrlProtocol.OP_SET_BAUD, 10400)).status)
        val beforeRetry = paramCalls
        assertEquals(SerialCtrlProtocol.STATUS_OK, dispatcher.handle(SerialCtrlRequest(SerialCtrlProtocol.OP_SET_BAUD, 9600)).status)
        assertEquals(beforeRetry + 1, paramCalls)

        // AWAITING_FRAME with PURGE_RX: redundant 10400 keeps it armed; real DTR=false flushes standalone break + RX purge first.
        assertEquals(SerialCtrlProtocol.STATUS_OK, dispatcher.handle(SerialCtrlRequest(SerialCtrlProtocol.OP_SET_BAUD, 10400)).status)
        order.clear()
        assertEquals(SerialCtrlProtocol.STATUS_OK, dispatcher.handle(SerialCtrlRequest(SerialCtrlProtocol.OP_SET_BREAK, 1)).status)
        nowNs += 25_000_000L
        assertEquals(SerialCtrlProtocol.STATUS_OK, dispatcher.handle(SerialCtrlRequest(SerialCtrlProtocol.OP_SET_BREAK, 0)).status)
        assertEquals(
            SerialCtrlProtocol.STATUS_OK,
            dispatcher.handle(SerialCtrlRequest(SerialCtrlProtocol.OP_PURGE, SerialCtrlProtocol.PURGE_RXCLEAR)).status,
        )
        assertEquals(SerialCtrlProtocol.STATUS_OK, dispatcher.handle(SerialCtrlRequest(SerialCtrlProtocol.OP_SET_BAUD, 10400)).status)
        assertEquals(listOf("flushPty(false,true)"), order)
        assertNotNull(coalescer.nextTimerDeadlineNs())

        order.clear()
        assertEquals(
            SerialCtrlProtocol.STATUS_OK,
            dispatcher.handle(SerialCtrlRequest(SerialCtrlProtocol.OP_SET_MODEM, SerialCtrlProtocol.MODEM_DTR, 0)).status,
        )
        assertEquals(1, dtrCalls)
        assertEquals(
            listOf("begin_rx_gate", "break_on", "break_off", "complete_rx_purge", "end_rx_gate", "dtr(false)"),
            order,
        )
        assertTrue(coalescer.isIdle())
    }
}
