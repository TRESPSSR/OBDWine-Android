package io.github.trespssr.vagwine.usb

import android.content.Context
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import io.github.trespssr.vagwine.model.DiagnosticPreset
import java.io.DataInputStream
import java.io.EOFException
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

data class FtdiBrokerDeviceDescriptor(
    val vendorId: Int,
    val productId: Int,
    val chipType: Int,
    val bcdDevice: Int,
    val serial: String,
    val description: String,
)

class FtdiD2xxBroker {
    private val running = AtomicBoolean(false)
    private val readerGen = AtomicInteger(0)
    private val activeClients = CopyOnWriteArrayList<Socket>()
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private var readerThread: Thread? = null

    private var connection: UsbDeviceConnection? = null
    private var usbInterface: UsbInterface? = null
    private var epIn: UsbEndpoint? = null
    private var epOut: UsbEndpoint? = null
    private var device: UsbDevice? = null
    private var chipType: Int = FtdiD2xxProtocol.FT_DEVICE_232R
    private var bcdDevice: Int = 0x0600
    private var serialStr: String = "RT000001"
    private var descStr: String = "Ross-Tech HEX-USB"
    private var locId: Int = 1

    private val openHandle = AtomicInteger(0)
    private val activeHandleId = AtomicInteger(1)
    private val ring = FtdiRingBuffer()

    @Volatile
    private var lastModemStatus: Int = 0x6000
    @Volatile
    private var lastDataWordValue: Int = 8 // 8N1
    @Volatile
    private var currentLatencyMs: Int = 16
    @Volatile
    private var currentBitMode: Int = 0
    @Volatile
    private var usbDebug: Boolean = false

    val listenPort: Int
        get() = serverSocket?.localPort ?: 0

    fun currentDeviceId(): Int? = device?.deviceId

    fun descriptorInfo(): FtdiBrokerDeviceDescriptor? = device?.let {
        FtdiBrokerDeviceDescriptor(
            vendorId = it.vendorId,
            productId = it.productId,
            chipType = chipType,
            bcdDevice = bcdDevice,
            serial = serialStr,
            description = descStr,
        )
    }

    fun start(
        context: Context,
        usbDevice: UsbDevice,
        diagnosticPreset: DiagnosticPreset,
        onLog: (String) -> Unit,
    ): Int? {
        if (running.get()) return serverSocket?.localPort
        val manager = context.getSystemService(UsbManager::class.java) ?: run {
            onLog("UsbManager unavailable")
            return null
        }
        if (!manager.hasPermission(usbDevice)) {
            onLog("USB permission not granted for ${usbDevice.deviceName}")
            return null
        }

        val intf = (0 until usbDevice.interfaceCount).map { usbDevice.getInterface(it) }
            .firstOrNull { findBulkEndpoint(it, UsbConstants.USB_DIR_IN) != null && findBulkEndpoint(it, UsbConstants.USB_DIR_OUT) != null }
            ?: run {
                onLog("No bulk IN/OUT interface found on ${usbDevice.deviceName}")
                return null
            }
        val inEp = findBulkEndpoint(intf, UsbConstants.USB_DIR_IN)
        val outEp = findBulkEndpoint(intf, UsbConstants.USB_DIR_OUT)
        if (inEp == null || outEp == null) {
            onLog("Missing bulk endpoints on ${usbDevice.deviceName}")
            return null
        }

        val conn = manager.openDevice(usbDevice) ?: run {
            onLog("Failed to open USB device ${usbDevice.deviceName}")
            return null
        }
        if (!conn.claimInterface(intf, true)) {
            onLog("Failed to claim USB interface on ${usbDevice.deviceName}")
            conn.close()
            return null
        }

        val raw = conn.rawDescriptors
        bcdDevice = if (raw != null && raw.size >= 14) {
            (raw[12].toInt() and 0xFF) or ((raw[13].toInt() and 0xFF) shl 8)
        } else {
            0x0600
        }
        chipType = FtdiD2xxProtocol.chipTypeFromBcdDevice(bcdDevice)
        serialStr = usbDevice.serialNumber?.takeIf { it.isNotBlank() } ?: "RT000001"
        descStr = usbDevice.productName?.takeIf { it.isNotBlank() } ?: "Ross-Tech HEX-USB"
        locId = usbDevice.deviceId.takeIf { it > 0 } ?: 1
        usbDebug = diagnosticPreset == DiagnosticPreset.USB_HID_SERIAL

        val srv = try {
            ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 16)
            }
        } catch (t: Throwable) {
            onLog("Failed to bind loopback FTDI broker socket: ${t.message}")
            runCatching { conn.releaseInterface(intf) }
            runCatching { conn.close() }
            return null
        }

        device = usbDevice
        connection = conn
        usbInterface = intf
        epIn = inEp
        epOut = outEp
        serverSocket = srv
        running.set(true)

        val gen = readerGen.incrementAndGet()
        readerThread = Thread({ bulkInLoop(gen, conn, inEp, onLog) }, "vagwine-ftdi-d2xx-in-$gen").apply {
            isDaemon = true
            priority = (Thread.NORM_PRIORITY + 2).coerceAtMost(Thread.MAX_PRIORITY)
            start()
        }
        acceptThread = Thread({ acceptLoop(srv, onLog) }, "vagwine-ftdi-d2xx-srv").apply {
            isDaemon = true
            start()
        }

        onLog(
            "FTDI D2XX broker active: %04x:%04x (%s serial=%s bcd=0x%04x chip=%d) on 127.0.0.1:%d".format(
                usbDevice.vendorId,
                usbDevice.productId,
                descStr,
                serialStr,
                bcdDevice,
                chipType,
                srv.localPort,
            ),
        )
        return srv.localPort
    }

    fun readEepromWord(wordOffset: Int): Int? {
        val conn = connection ?: return null
        val buf = ByteArray(2)
        val n = conn.controlTransfer(
            FTDI_IN_REQTYPE,
            SIO_READ_EEPROM,
            0,
            wordOffset and 0xFFFF,
            buf,
            2,
            1000,
        )
        if (n < 2) return null
        return (buf[0].toInt() and 0xFF) or ((buf[1].toInt() and 0xFF) shl 8)
    }

    @Synchronized
    fun reattachDevice(
        context: Context,
        usbDevice: UsbDevice,
        onLog: (String) -> Unit,
    ): Boolean {
        if (!running.get()) return false
        val manager = context.getSystemService(UsbManager::class.java) ?: return false
        if (!manager.hasPermission(usbDevice)) {
            onLog("USB permission missing on reattach for ${usbDevice.deviceName}")
            return false
        }
        val intf = (0 until usbDevice.interfaceCount).map { usbDevice.getInterface(it) }
            .firstOrNull { findBulkEndpoint(it, UsbConstants.USB_DIR_IN) != null && findBulkEndpoint(it, UsbConstants.USB_DIR_OUT) != null }
            ?: return false
        val inEp = findBulkEndpoint(intf, UsbConstants.USB_DIR_IN) ?: return false
        val outEp = findBulkEndpoint(intf, UsbConstants.USB_DIR_OUT) ?: return false
        val conn = manager.openDevice(usbDevice) ?: return false
        if (!conn.claimInterface(intf, true)) {
            runCatching { conn.close() }
            return false
        }

        val prevConn = connection
        val prevIntf = usbInterface
        readerGen.incrementAndGet()
        if (prevConn != null && prevIntf != null) {
            runCatching { prevConn.releaseInterface(prevIntf) }
        }
        runCatching { prevConn?.close() }

        val raw = conn.rawDescriptors
        bcdDevice = if (raw != null && raw.size >= 14) {
            (raw[12].toInt() and 0xFF) or ((raw[13].toInt() and 0xFF) shl 8)
        } else {
            0x0600
        }
        chipType = FtdiD2xxProtocol.chipTypeFromBcdDevice(bcdDevice)
        serialStr = usbDevice.serialNumber?.takeIf { it.isNotBlank() } ?: serialStr
        descStr = usbDevice.productName?.takeIf { it.isNotBlank() } ?: descStr
        locId = usbDevice.deviceId.takeIf { it > 0 } ?: locId

        device = usbDevice
        connection = conn
        usbInterface = intf
        epIn = inEp
        epOut = outEp
        ring.purge()

        val gen = readerGen.incrementAndGet()
        readerThread = Thread({ bulkInLoop(gen, conn, inEp, onLog) }, "vagwine-ftdi-d2xx-in-$gen").apply {
            isDaemon = true
            priority = (Thread.NORM_PRIORITY + 2).coerceAtMost(Thread.MAX_PRIORITY)
            start()
        }
        onLog("FTDI D2XX broker reattached: %04x:%04x (%s)".format(usbDevice.vendorId, usbDevice.productId, descStr))
        return true
    }

    fun stop() {
        running.set(false)
        readerGen.incrementAndGet()
        ring.purge()
        ring.wakeAll()
        activeClients.forEach { runCatching { it.close() } }
        activeClients.clear()
        runCatching { serverSocket?.close() }
        serverSocket = null
        runCatching {
            val c = connection
            val intf = usbInterface
            if (c != null && intf != null) c.releaseInterface(intf)
            c?.close()
        }
        connection = null
        usbInterface = null
        epIn = null
        epOut = null
        device = null
    }

    private fun acceptLoop(srv: ServerSocket, onLog: (String) -> Unit) {
        while (running.get()) {
            val client = try {
                srv.accept().apply { tcpNoDelay = true }
            } catch (_: Throwable) {
                break
            }
            activeClients += client
            Thread({ handleClient(client, onLog) }, "vagwine-ftdi-rpc").apply {
                isDaemon = true
                start()
            }
        }
    }

    private fun bulkInLoop(gen: Int, conn: UsbDeviceConnection, inEp: UsbEndpoint, onLog: (String) -> Unit) {
        val maxPkt = inEp.maxPacketSize.coerceAtLeast(64)
        val raw = ByteArray(maxPkt * 8)
        while (running.get() && readerGen.get() == gen) {
            val n = conn.bulkTransfer(inEp, raw, raw.size, 50)
            if (n > 0) {
                val (modemPair, payload) = FtdiD2xxProtocol.stripBulkInPackets(raw, n, maxPkt)
                val prevModem = lastModemStatus
                lastModemStatus = modemPair
                var newEvents = 0
                if ((modemPair and 0xFF) != (prevModem and 0xFF)) {
                    newEvents = newEvents or FtdiD2xxProtocol.FT_EVENT_MODEM_STATUS
                }
                if (payload.isNotEmpty()) {
                    ring.append(payload)
                    newEvents = newEvents or FtdiD2xxProtocol.FT_EVENT_RXCHAR
                    if (usbDebug) {
                        onLog(HidBrokerProtocol.formatHexDump("D2XX IN", payload))
                    }
                }
                if (newEvents != 0) {
                    ring.recordEvent(newEvents)
                }
            } else if (n < 0) {
                // Normal bulk IN timeout returns -1 when no data arrived; stay quiet.
                if (!running.get()) break
            }
        }
    }

    private fun handleClient(sock: Socket, onLog: (String) -> Unit) {
        try {
            sock.use { s ->
                val inp = DataInputStream(s.getInputStream())
                val out = s.getOutputStream()
                val hdr = ByteArray(16)
                while (running.get()) {
                    try {
                        inp.readFully(hdr)
                    } catch (_: EOFException) {
                        break
                    } catch (_: Throwable) {
                        break
                    }
                    val bb = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN)
                    val magic = bb.int
                    val cmd = bb.short.toInt() and 0xFFFF
                    val flags = bb.short.toInt() and 0xFFFF
                    val handle = bb.int
                    val len = bb.int
                    if (magic != FtdiD2xxProtocol.MAGIC || len < 0 || len > 1024 * 1024) break
                    val payload = if (len > 0) ByteArray(len).also { inp.readFully(it) } else ByteArray(0)
                    val resp = dispatch(cmd, flags, handle, payload, onLog)
                    writeResponse(out, resp)
                }
            }
        } finally {
            activeClients.remove(sock)
        }
    }

    private fun writeResponse(out: OutputStream, data: ByteArray) {
        out.write(data)
        out.flush()
    }

    private fun dispatch(cmd: Int, flags: Int, handle: Int, payload: ByteArray, onLog: (String) -> Unit): ByteArray {
        val dev = device ?: return FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_DEVICE_NOT_FOUND)
        val conn = connection ?: return FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_DEVICE_NOT_FOUND)
        val pb = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN)

        if (cmd == FtdiD2xxProtocol.CMD_LIST_INFO) {
            val isOpenFlag = if (openHandle.get() != 0) 1 else 0
            return FtdiD2xxProtocol.buildResponse(
                FtdiD2xxProtocol.FT_OK,
                FtdiD2xxProtocol.buildDeviceInfoPayload(
                    count = 1,
                    flags = isOpenFlag,
                    chipType = chipType,
                    vendorId = dev.vendorId,
                    productId = dev.productId,
                    locId = locId,
                    serial = serialStr,
                    description = descStr,
                ),
            )
        }

        if (cmd == FtdiD2xxProtocol.CMD_OPEN) {
            val idx = if (payload.size >= 4) pb.int else 0
            if (idx != 0) return FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_DEVICE_NOT_FOUND)
            val newHandle = activeHandleId.incrementAndGet()
            openHandle.set(newHandle)
            ring.purge()
            vendorOut(conn, SIO_RESET, 0, 0)
            if (usbDebug) onLog("D2XX OPEN -> handle=$newHandle")
            val out = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(newHandle).array()
            return FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_OK, out)
        }

        if (openHandle.get() == 0 || handle != openHandle.get()) {
            return FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_INVALID_HANDLE)
        }

        return when (cmd) {
            FtdiD2xxProtocol.CMD_CLOSE -> {
                openHandle.set(0)
                ring.purge()
                if (usbDebug) onLog("D2XX CLOSE")
                FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_OK)
            }
            FtdiD2xxProtocol.CMD_RESET -> {
                val rc = vendorOut(conn, SIO_RESET, 0, 0)
                if (rc >= 0 && flags == 0) ring.purge()
                FtdiD2xxProtocol.buildResponse(if (rc >= 0) FtdiD2xxProtocol.FT_OK else FtdiD2xxProtocol.FT_IO_ERROR)
            }
            FtdiD2xxProtocol.CMD_PURGE -> {
                val mask = if (payload.size >= 4) pb.int else 3
                var ok = true
                if ((mask and FtdiD2xxProtocol.FT_PURGE_RX) != 0) {
                    if (vendorOut(conn, SIO_RESET, SIO_RESET_PURGE_RX, 0) < 0) ok = false
                    ring.purge()
                }
                if ((mask and FtdiD2xxProtocol.FT_PURGE_TX) != 0) {
                    if (vendorOut(conn, SIO_RESET, SIO_RESET_PURGE_TX, 0) < 0) ok = false
                }
                if (usbDebug) onLog("D2XX PURGE mask=$mask")
                FtdiD2xxProtocol.buildResponse(if (ok) FtdiD2xxProtocol.FT_OK else FtdiD2xxProtocol.FT_IO_ERROR)
            }
            FtdiD2xxProtocol.CMD_SET_BAUD -> {
                val baud = if (payload.size >= 4) pb.int else 9600
                val (wVal, wIdx) = FtdiD2xxProtocol.encodeBaudDivisor(baud)
                val rc = vendorOut(conn, SIO_SET_BAUDRATE, wVal, wIdx)
                if (usbDebug) onLog("D2XX SET_BAUD $baud (wVal=0x%04x wIdx=0x%04x) rc=$rc".format(wVal, wIdx))
                FtdiD2xxProtocol.buildResponse(if (rc >= 0) FtdiD2xxProtocol.FT_OK else FtdiD2xxProtocol.FT_IO_ERROR)
            }
            FtdiD2xxProtocol.CMD_SET_DIVISOR -> {
                val div = if (payload.size >= 2) (pb.short.toInt() and 0xFFFF) else 0
                val rc = vendorOut(conn, SIO_SET_BAUDRATE, div, 0)
                if (usbDebug) onLog("D2XX SET_DIVISOR $div rc=$rc")
                FtdiD2xxProtocol.buildResponse(if (rc >= 0) FtdiD2xxProtocol.FT_OK else FtdiD2xxProtocol.FT_IO_ERROR)
            }
            FtdiD2xxProtocol.CMD_SET_DATA -> {
                if (payload.size < 3) return FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_INVALID_PARAMETER)
                val bits = payload[0].toInt() and 0xFF
                val stopBits = payload[1].toInt() and 0xFF
                val parity = payload[2].toInt() and 0xFF
                val wVal = (bits and 0xFF) or
                    ((parity and 0x07) shl 8) or
                    (if (stopBits == 2) (2 shl 11) else 0)
                lastDataWordValue = wVal
                val rc = vendorOut(conn, SIO_SET_DATA, wVal, 0)
                if (usbDebug) onLog("D2XX SET_DATA bits=$bits stop=$stopBits parity=$parity rc=$rc")
                FtdiD2xxProtocol.buildResponse(if (rc >= 0) FtdiD2xxProtocol.FT_OK else FtdiD2xxProtocol.FT_IO_ERROR)
            }
            FtdiD2xxProtocol.CMD_SET_FLOW -> {
                if (payload.size < 4) return FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_INVALID_PARAMETER)
                val flow = pb.short.toInt() and 0xFFFF
                val xon = pb.get().toInt() and 0xFF
                val xoff = pb.get().toInt() and 0xFF
                val wVal = if (flow == 0x0400) ((xoff shl 8) or xon) else 0
                val rc = vendorOut(conn, SIO_SET_FLOW_CTRL, wVal, flow)
                if (usbDebug) onLog("D2XX SET_FLOW 0x%04x rc=$rc".format(flow))
                FtdiD2xxProtocol.buildResponse(if (rc >= 0) FtdiD2xxProtocol.FT_OK else FtdiD2xxProtocol.FT_IO_ERROR)
            }
            FtdiD2xxProtocol.CMD_SET_MODEM_CTRL -> {
                if (payload.size < 2) return FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_INVALID_PARAMETER)
                val op = payload[0].toInt() and 0xFF
                val state = payload[1].toInt() and 0xFF
                val rc = when (op) {
                    1 -> vendorOut(conn, SIO_SET_MODEM_CTRL, if (state != 0) 0x0101 else 0x0100, 0)
                    2 -> vendorOut(conn, SIO_SET_MODEM_CTRL, if (state != 0) 0x0202 else 0x0200, 0)
                    3 -> {
                        val breakVal = if (state != 0) (lastDataWordValue or 0x4000) else (lastDataWordValue and 0x4000.inv())
                        lastDataWordValue = breakVal
                        vendorOut(conn, SIO_SET_DATA, breakVal, 0)
                    }
                    else -> -1
                }
                if (usbDebug) onLog("D2XX MODEM op=$op state=$state rc=$rc")
                FtdiD2xxProtocol.buildResponse(if (rc >= 0) FtdiD2xxProtocol.FT_OK else FtdiD2xxProtocol.FT_IO_ERROR)
            }
            FtdiD2xxProtocol.CMD_SET_LATENCY -> {
                val timer = if (payload.isNotEmpty()) (payload[0].toInt() and 0xFF) else 16
                val rc = vendorOut(conn, SIO_SET_LATENCY_TIMER, timer, 0)
                if (rc >= 0) currentLatencyMs = timer
                if (usbDebug) onLog("D2XX SET_LATENCY $timer ms rc=$rc")
                FtdiD2xxProtocol.buildResponse(if (rc >= 0) FtdiD2xxProtocol.FT_OK else FtdiD2xxProtocol.FT_IO_ERROR)
            }
            FtdiD2xxProtocol.CMD_GET_LATENCY -> {
                val buf = ByteArray(1)
                val rc = conn.controlTransfer(FTDI_IN_REQTYPE, SIO_GET_LATENCY_TIMER, 0, 0, buf, 1, 1000)
                val timer = if (rc >= 1) buf[0] else currentLatencyMs.toByte()
                FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_OK, byteArrayOf(timer))
            }
            FtdiD2xxProtocol.CMD_SET_CHARS -> {
                if (payload.size < 4) return FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_INVALID_PARAMETER)
                val evCh = payload[0].toInt() and 0xFF
                val evEn = payload[1].toInt() and 0xFF
                val erCh = payload[2].toInt() and 0xFF
                val erEn = payload[3].toInt() and 0xFF
                val rc1 = vendorOut(conn, SIO_SET_EVENT_CHAR, evCh or (if (evEn != 0) 0x0100 else 0), 0)
                val rc2 = vendorOut(conn, SIO_SET_ERROR_CHAR, erCh or (if (erEn != 0) 0x0100 else 0), 0)
                FtdiD2xxProtocol.buildResponse(if (rc1 >= 0 && rc2 >= 0) FtdiD2xxProtocol.FT_OK else FtdiD2xxProtocol.FT_IO_ERROR)
            }
            FtdiD2xxProtocol.CMD_SET_BITMODE -> {
                if (payload.size < 2) return FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_INVALID_PARAMETER)
                val mask = payload[0].toInt() and 0xFF
                val enable = payload[1].toInt() and 0xFF
                val rc = vendorOut(conn, SIO_SET_BITMODE, mask or (enable shl 8), 0)
                if (rc >= 0) currentBitMode = enable
                FtdiD2xxProtocol.buildResponse(if (rc >= 0) FtdiD2xxProtocol.FT_OK else FtdiD2xxProtocol.FT_IO_ERROR)
            }
            FtdiD2xxProtocol.CMD_GET_BITMODE -> {
                val buf = ByteArray(1)
                val rc = conn.controlTransfer(FTDI_IN_REQTYPE, SIO_READ_PINS, 0, 0, buf, 1, 1000)
                if (rc >= 1) {
                    FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_OK, byteArrayOf(buf[0]))
                } else {
                    FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_IO_ERROR)
                }
            }
            FtdiD2xxProtocol.CMD_GET_MODEM_STATUS -> {
                val buf = ByteArray(2)
                val rc = conn.controlTransfer(FTDI_IN_REQTYPE, SIO_POLL_MODEM_STATUS, 0, 0, buf, 2, 1000)
                val ms = if (rc >= 2) {
                    (buf[0].toInt() and 0xFF) or ((buf[1].toInt() and 0xFF) shl 8)
                } else {
                    lastModemStatus
                }
                val out = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(ms).array()
                FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_OK, out)
            }
            FtdiD2xxProtocol.CMD_GET_STATUS -> {
                val (rxCount, ev) = ring.consumeStatus()
                val out = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
                    .putInt(rxCount)
                    .putInt(0)
                    .putInt(ev)
                    .array()
                FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_OK, out)
            }
            FtdiD2xxProtocol.CMD_READ -> {
                if (payload.size < 8) return FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_INVALID_PARAMETER)
                val minBytes = pb.int.coerceIn(0, 65536)
                val timeoutMs = pb.int.coerceIn(0, 60_000)
                val maxFetchBytes = if (payload.size >= 12) {
                    pb.int.coerceIn(minBytes, 65536)
                } else {
                    minBytes
                }
                val data = ring.read(minBytes, maxFetchBytes, timeoutMs) { running.get() }
                if (usbDebug && data.isNotEmpty()) {
                    onLog(HidBrokerProtocol.formatHexDump("D2XX READ", data))
                }
                FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_OK, data)
            }
            FtdiD2xxProtocol.CMD_WRITE -> {
                val outEp = epOut ?: return FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_IO_ERROR)
                var sent = 0
                while (sent < payload.size) {
                    val chunkLen = minOf(payload.size - sent, 4096)
                    val slice = payload.copyOfRange(sent, sent + chunkLen)
                    val n = conn.bulkTransfer(outEp, slice, chunkLen, 2000)
                    if (n < 0) break
                    sent += n
                    if (n == 0) break
                }
                if (usbDebug && payload.isNotEmpty()) {
                    onLog(HidBrokerProtocol.formatHexDump("D2XX WRITE($sent)", payload))
                }
                val out = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(sent).array()
                FtdiD2xxProtocol.buildResponse(if (sent == payload.size) FtdiD2xxProtocol.FT_OK else FtdiD2xxProtocol.FT_IO_ERROR, out)
            }
            FtdiD2xxProtocol.CMD_READ_EE -> {
                if (payload.size < 4) return FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_INVALID_PARAMETER)
                val wordOff = pb.int
                val word = readEepromWord(wordOff)
                    ?: return FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_IO_ERROR)
                if (usbDebug) onLog("D2XX READ_EE[0x%02x]=0x%04x".format(wordOff, word))
                val out = ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN).putShort(word.toShort()).array()
                FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_OK, out)
            }
            FtdiD2xxProtocol.CMD_WAIT_EVENT -> {
                if (payload.size < 8) return FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_INVALID_PARAMETER)
                val wantMask = pb.int
                val timeoutMs = pb.int.coerceIn(10, 1000)
                val matched = ring.waitForEvent(wantMask, timeoutMs) { running.get() }
                val out = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(matched).array()
                FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_OK, out)
            }
            else -> FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_NOT_SUPPORTED)
        }
    }

    private fun vendorOut(conn: UsbDeviceConnection, request: Int, value: Int, index: Int): Int =
        conn.controlTransfer(FTDI_OUT_REQTYPE, request, value, index, null, 0, 1000)

    private fun findBulkEndpoint(intf: UsbInterface, dir: Int): UsbEndpoint? {
        for (i in 0 until intf.endpointCount) {
            val ep = intf.getEndpoint(i)
            if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK && ep.direction == dir) {
                return ep
            }
        }
        return null
    }

    companion object {
        private const val FTDI_OUT_REQTYPE = UsbConstants.USB_TYPE_VENDOR or UsbConstants.USB_DIR_OUT
        private const val FTDI_IN_REQTYPE = UsbConstants.USB_TYPE_VENDOR or UsbConstants.USB_DIR_IN

        private const val SIO_RESET = 0x00
        private const val SIO_RESET_PURGE_RX = 1
        private const val SIO_RESET_PURGE_TX = 2
        private const val SIO_SET_MODEM_CTRL = 0x01
        private const val SIO_SET_FLOW_CTRL = 0x02
        private const val SIO_SET_BAUDRATE = 0x03
        private const val SIO_SET_DATA = 0x04
        private const val SIO_POLL_MODEM_STATUS = 0x05
        private const val SIO_SET_EVENT_CHAR = 0x06
        private const val SIO_SET_ERROR_CHAR = 0x07
        private const val SIO_SET_LATENCY_TIMER = 0x09
        private const val SIO_GET_LATENCY_TIMER = 0x0A
        private const val SIO_SET_BITMODE = 0x0B
        private const val SIO_READ_PINS = 0x0C
        private const val SIO_READ_EEPROM = 0x90
    }
}

internal class FtdiRingBuffer(private val capacity: Int = 65536) {
    private val ringLock = Object()
    private val buf = ByteArray(capacity)
    private var head = 0
    private var tail = 0
    private var ringCount = 0
    private var eventDWord = 0

    fun count(): Int = synchronized(ringLock) { ringCount }

    fun append(data: ByteArray) {
        if (data.isEmpty()) return
        synchronized(ringLock) {
            var srcOff = 0
            var len = data.size
            if (len >= capacity) {
                srcOff = len - capacity
                len = capacity
                head = 0
                tail = 0
                ringCount = 0
            } else if (ringCount + len > capacity) {
                val drop = ringCount + len - capacity
                head = (head + drop) % capacity
                ringCount -= drop
            }
            val firstPart = minOf(len, capacity - tail)
            System.arraycopy(data, srcOff, buf, tail, firstPart)
            val secondPart = len - firstPart
            if (secondPart > 0) {
                System.arraycopy(data, srcOff + firstPart, buf, 0, secondPart)
            }
            tail = (tail + len) % capacity
            ringCount += len
            ringLock.notifyAll()
        }
    }

    fun read(
        minBytes: Int,
        maxFetchBytes: Int = minBytes,
        timeoutMs: Int,
        isRunning: () -> Boolean = { true },
    ): ByteArray {
        if (minBytes <= 0 || maxFetchBytes <= 0) return ByteArray(0)
        val targetMin = minBytes.coerceIn(1, capacity)
        val targetMax = maxFetchBytes.coerceIn(targetMin, capacity)
        val deadline = System.currentTimeMillis() + timeoutMs.coerceIn(0, 60_000)
        synchronized(ringLock) {
            while (ringCount < targetMin && isRunning()) {
                val rem = deadline - System.currentTimeMillis()
                if (rem <= 0) break
                ringLock.wait(minOf(rem, 50L))
            }
            val n = minOf(targetMax, ringCount)
            if (n <= 0) return ByteArray(0)
            val out = ByteArray(n)
            val firstPart = minOf(n, capacity - head)
            System.arraycopy(buf, head, out, 0, firstPart)
            val secondPart = n - firstPart
            if (secondPart > 0) {
                System.arraycopy(buf, 0, out, firstPart, secondPart)
            }
            head = (head + n) % capacity
            ringCount -= n
            return out
        }
    }

    fun purge() {
        synchronized(ringLock) {
            head = 0
            tail = 0
            ringCount = 0
            eventDWord = eventDWord and FtdiD2xxProtocol.FT_EVENT_RXCHAR.inv()
            ringLock.notifyAll()
        }
    }

    fun recordEvent(mask: Int) {
        if (mask == 0) return
        synchronized(ringLock) {
            eventDWord = eventDWord or mask
            ringLock.notifyAll()
        }
    }

    fun consumeEvents(): Int = synchronized(ringLock) {
        val ev = eventDWord
        eventDWord = 0
        ev
    }

    fun consumeStatus(): Pair<Int, Int> = synchronized(ringLock) {
        val ev = eventDWord
        eventDWord = 0
        ringCount to ev
    }

    fun waitForEvent(
        wantMask: Int,
        timeoutMs: Int,
        isRunning: () -> Boolean = { true },
    ): Int {
        val deadline = System.currentTimeMillis() + timeoutMs.coerceIn(1, 60_000)
        synchronized(ringLock) {
            while (isRunning()) {
                val cur = (if (ringCount > 0) FtdiD2xxProtocol.FT_EVENT_RXCHAR else 0) or eventDWord
                if ((cur and wantMask) != 0) {
                    return cur and wantMask
                }
                val rem = deadline - System.currentTimeMillis()
                if (rem <= 0) break
                ringLock.wait(minOf(rem, 50L))
            }
            return 0
        }
    }

    fun wakeAll() {
        synchronized(ringLock) {
            ringLock.notifyAll()
        }
    }
}
