package io.github.trespssr.vagwine.usb

import android.content.Context
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.SystemClock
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
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

data class FtdiBrokerDeviceDescriptor(
    val vendorId: Int,
    val productId: Int,
    val chipType: Int,
    val bcdDevice: Int,
    val serial: String,
    val description: String,
)

class FtdiD2xxBroker(
    private val sessionToken: ByteArray = ByteArray(0),
) {
    private val lifecycleLock = Any()
    private val usbIoLock = Any()
    private val running = AtomicBoolean(false)
    private val readerGen = AtomicInteger(0)
    private val keepaliveGen = AtomicInteger(0)
    private val purgeGen = AtomicInteger(0)
    @Volatile
    private var lastUsbActivityMs: Long = SystemClock.elapsedRealtime()
    private val activeClients = CopyOnWriteArrayList<Socket>()
    @Volatile
    private var serverSocket: ServerSocket? = null
    @Volatile
    private var acceptThread: Thread? = null
    @Volatile
    private var readerThread: Thread? = null
    @Volatile
    private var keepaliveThread: Thread? = null

    @Volatile
    private var connection: UsbDeviceConnection? = null
    @Volatile
    private var usbInterface: UsbInterface? = null
    @Volatile
    private var epIn: UsbEndpoint? = null
    @Volatile
    private var epOut: UsbEndpoint? = null
    @Volatile
    private var device: UsbDevice? = null
    @Volatile
    private var ftdiChannelIndex: Int = 1
    @Volatile
    private var chipType: Int = FtdiD2xxProtocol.FT_DEVICE_232R
    @Volatile
    private var bcdDevice: Int = 0x0600
    @Volatile
    private var serialStr: String = "RT000001"
    @Volatile
    private var descStr: String = "USB Serial Interface"
    @Volatile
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
    private var writeTimeoutMs: Int = 2000
    @Volatile
    private var usbDebug: Boolean = false

    val listenPort: Int
        get() = serverSocket?.localPort ?: 0

    fun currentDeviceId(): Int? = synchronized(usbIoLock) { device?.deviceId }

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
    ): Int? = synchronized(lifecycleLock) {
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
        bcdDevice = UsbDescriptorHelper.parseBcdDevice(raw) ?: 0x0600
        chipType = FtdiD2xxProtocol.chipTypeFromBcdDevice(bcdDevice)
        serialStr = runCatching { usbDevice.serialNumber }.getOrNull()?.takeIf { it.isNotBlank() }
            ?: UsbDescriptorHelper.readUsbStringDescriptor(conn, raw, 16)
            ?: "RT000001"
        descStr = runCatching { usbDevice.productName }.getOrNull()?.takeIf { it.isNotBlank() }
            ?: UsbDescriptorHelper.readUsbStringDescriptor(conn, raw, 15)
            ?: "USB Serial Interface"
        locId = usbDevice.deviceId.takeIf { it > 0 } ?: 1
        ftdiChannelIndex = intf.id + 1
        usbDebug = diagnosticPreset == DiagnosticPreset.USB_HID_SERIAL
        lastUsbActivityMs = SystemClock.elapsedRealtime()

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

        lastUsbActivityMs = SystemClock.elapsedRealtime()
        val gen = readerGen.incrementAndGet()
        readerThread = Thread({ bulkInLoop(gen, conn, inEp, onLog) }, "vagwine-ftdi-d2xx-in-$gen").apply {
            isDaemon = true
            priority = (Thread.NORM_PRIORITY + 2).coerceAtMost(Thread.MAX_PRIORITY)
            start()
        }
        startKeepaliveLoop(keepaliveGen.incrementAndGet(), conn, onLog)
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

    fun readEepromWord(wordOffset: Int): Int? = synchronized(usbIoLock) {
        val conn = connection ?: return null
        val buf = ByteArray(2)
        val rc = conn.controlTransfer(
            FTDI_IN_REQTYPE,
            SIO_READ_EEPROM,
            0,
            wordOffset and 0xFFFF,
            buf,
            2,
            1000,
        )
        if (rc < 2) return null
        lastUsbActivityMs = SystemClock.elapsedRealtime()
        (buf[0].toInt() and 0xFF) or ((buf[1].toInt() and 0xFF) shl 8)
    }

    fun reattachDevice(
        context: Context,
        usbDevice: UsbDevice,
        onLog: (String) -> Unit,
    ): Boolean = synchronized(lifecycleLock) {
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
        val prevReader = readerThread
        val prevKeepalive = keepaliveThread
        readerThread = null
        keepaliveThread = null
        readerGen.incrementAndGet()
        keepaliveGen.incrementAndGet()
        joinThreadQuietly(prevReader)
        joinThreadQuietly(prevKeepalive)
        synchronized(usbIoLock) {
            if (prevConn != null && prevIntf != null) {
                runCatching { prevConn.releaseInterface(prevIntf) }
            }
            runCatching { prevConn?.close() }
        }

        val raw = conn.rawDescriptors
        bcdDevice = UsbDescriptorHelper.parseBcdDevice(raw) ?: 0x0600
        chipType = FtdiD2xxProtocol.chipTypeFromBcdDevice(bcdDevice)
        serialStr = runCatching { usbDevice.serialNumber }.getOrNull()?.takeIf { it.isNotBlank() }
            ?: UsbDescriptorHelper.readUsbStringDescriptor(conn, raw, 16)
            ?: serialStr
        descStr = runCatching { usbDevice.productName }.getOrNull()?.takeIf { it.isNotBlank() }
            ?: UsbDescriptorHelper.readUsbStringDescriptor(conn, raw, 15)
            ?: descStr
        locId = usbDevice.deviceId.takeIf { it > 0 } ?: locId
        openHandle.set(0)
        ring.purge()
        ring.wakeAll()
        synchronized(usbIoLock) {
            device = usbDevice
            connection = conn
            usbInterface = intf
            epIn = inEp
            epOut = outEp
            ftdiChannelIndex = intf.id + 1
        }

        lastUsbActivityMs = SystemClock.elapsedRealtime()
        val gen = readerGen.incrementAndGet()
        readerThread = Thread({ bulkInLoop(gen, conn, inEp, onLog) }, "vagwine-ftdi-d2xx-in-$gen").apply {
            isDaemon = true
            priority = (Thread.NORM_PRIORITY + 2).coerceAtMost(Thread.MAX_PRIORITY)
            start()
        }
        startKeepaliveLoop(keepaliveGen.incrementAndGet(), conn, onLog)
        onLog("FTDI D2XX broker reattached: %04x:%04x (%s ch=%d)".format(usbDevice.vendorId, usbDevice.productId, descStr, ftdiChannelIndex))
        return true
    }

    fun onDeviceDetached(onLog: (String) -> Unit) = synchronized(lifecycleLock) {
        if (!running.get() || connection == null) return
        val prevReader = readerThread
        val prevKeepalive = keepaliveThread
        readerThread = null
        keepaliveThread = null
        readerGen.incrementAndGet()
        keepaliveGen.incrementAndGet()
        openHandle.set(0)
        ring.purge()
        ring.wakeAll()
        joinThreadQuietly(prevReader)
        joinThreadQuietly(prevKeepalive)
        synchronized(usbIoLock) {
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
        onLog("FTDI D2XX device detached; keeping broker socket alive for replug")
    }

    private fun joinThreadQuietly(t: Thread?) {
        if (t != null && t !== Thread.currentThread() && t.isAlive) {
            runCatching { t.interrupt() }
            runCatching { t.join(1_000L) }
        }
    }

    fun stop() = synchronized(lifecycleLock) {
        running.set(false)
        readerGen.incrementAndGet()
        keepaliveGen.incrementAndGet()
        val prevReader = readerThread
        val prevKeepalive = keepaliveThread
        val prevAccept = acceptThread
        readerThread = null
        keepaliveThread = null
        acceptThread = null
        openHandle.set(0)
        ring.purge()
        ring.wakeAll()
        activeClients.forEach { runCatching { it.close() } }
        activeClients.clear()
        runCatching { serverSocket?.close() }
        serverSocket = null
        joinThreadQuietly(prevAccept)
        joinThreadQuietly(prevReader)
        joinThreadQuietly(prevKeepalive)
        synchronized(usbIoLock) {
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
        var fastErrCount = 0
        while (running.get() && readerGen.get() == gen) {
            if (!ring.waitForSpace(raw.size, 50L) { running.get() && readerGen.get() == gen }) {
                continue
            }
            val pg = purgeGen.get()
            val t0 = SystemClock.elapsedRealtime()
            val n = conn.bulkTransfer(inEp, raw, raw.size, 50)
            if (n > 0) {
                fastErrCount = 0
                lastUsbActivityMs = SystemClock.elapsedRealtime()
                if (purgeGen.get() != pg) {
                    continue
                }
                val (modemPair, payload) = FtdiD2xxProtocol.stripBulkInPackets(raw, n, maxPkt)
                val prevModem = lastModemStatus
                lastModemStatus = modemPair
                var newEvents = 0
                if ((modemPair and 0xFF) != (prevModem and 0xFF)) {
                    newEvents = newEvents or FtdiD2xxProtocol.FT_EVENT_MODEM_STATUS
                }
                if (payload.isNotEmpty()) {
                    val dropped = ring.append(payload)
                    if (dropped > 0) {
                        onLog("[usb] WARNING: FTDI RX buffer overrun dropped $dropped byte(s)")
                    }
                    newEvents = newEvents or FtdiD2xxProtocol.FT_EVENT_RXCHAR
                    if (usbDebug) {
                        onLog(HidBrokerProtocol.formatHexDump("D2XX IN", payload))
                    }
                }
                if (newEvents != 0) {
                    ring.recordEvent(newEvents)
                }
            } else if (n < 0) {
                if (!running.get() || readerGen.get() != gen) break
                val elapsed = SystemClock.elapsedRealtime() - t0
                if (elapsed < 5L) {
                    fastErrCount++
                    try {
                        Thread.sleep(if (fastErrCount >= 5) 50L else 15L)
                    } catch (_: InterruptedException) {
                        break
                    }
                } else {
                    fastErrCount = 0
                }
            }
        }
    }

    private fun startKeepaliveLoop(gen: Int, conn: UsbDeviceConnection, onLog: (String) -> Unit) {
        keepaliveThread = Thread({
            val buf = ByteArray(2)
            var warnLogged = false
            while (running.get() && keepaliveGen.get() == gen) {
                try {
                    Thread.sleep(5000L)
                } catch (_: InterruptedException) {
                    break
                }
                if (!running.get() || keepaliveGen.get() != gen) break
                val idleMs = SystemClock.elapsedRealtime() - lastUsbActivityMs
                if (idleMs >= 25_000L) {
                    val rc = runCatching {
                        synchronized(usbIoLock) {
                            if (connection !== conn) -1
                            else conn.controlTransfer(FTDI_IN_REQTYPE, SIO_POLL_MODEM_STATUS, 0, ftdiChannelIndex, buf, 2, 1000)
                        }
                    }.getOrDefault(-1)
                    if (rc >= 2) {
                        lastUsbActivityMs = SystemClock.elapsedRealtime()
                        lastModemStatus = (buf[0].toInt() and 0xFF) or ((buf[1].toInt() and 0xFF) shl 8)
                        warnLogged = false
                    } else if (!warnLogged) {
                        warnLogged = true
                        onLog("FTDI D2XX keepalive poll returned $rc")
                    }
                }
            }
        }, "vagwine-ftdi-d2xx-keepalive-$gen").apply { isDaemon = true; start() }
    }

    private fun handleClient(sock: Socket, onLog: (String) -> Unit) {
        try {
            sock.use { s ->
                val inp = DataInputStream(s.getInputStream())
                val out = s.getOutputStream()
                val hdr = ByteArray(16)
                var authenticated = sessionToken.isEmpty()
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
                    if (!authenticated) {
                        if (cmd != FtdiD2xxProtocol.CMD_AUTH || !MessageDigest.isEqual(payload, sessionToken)) {
                            writeResponse(out, FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_INVALID_HANDLE))
                            break
                        }
                        authenticated = true
                        writeResponse(out, FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_OK))
                        continue
                    }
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
        val dev = device
        val conn = connection
        val pb = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN)

        if (cmd == FtdiD2xxProtocol.CMD_LIST_INFO) {
            if (dev == null) {
                return FtdiD2xxProtocol.buildResponse(
                    FtdiD2xxProtocol.FT_OK,
                    FtdiD2xxProtocol.buildDeviceInfoPayload(
                        count = 0,
                        flags = 0,
                        chipType = chipType,
                        vendorId = 0,
                        productId = 0,
                        locId = 0,
                        serial = "",
                        description = "",
                    ),
                )
            }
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

        if (dev == null || conn == null) {
            return FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_DEVICE_NOT_FOUND)
        }

        if (cmd == FtdiD2xxProtocol.CMD_OPEN) {
            val idx = if (payload.size >= 4) pb.int else 0
            if (idx != 0) return FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_DEVICE_NOT_FOUND)
            return synchronized(usbIoLock) {
                val curConn = connection ?: return@synchronized FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_DEVICE_NOT_FOUND)
                val newHandle = activeHandleId.incrementAndGet()
                openHandle.set(newHandle)
                writeTimeoutMs = 2000
                purgeGen.incrementAndGet()
                ring.purge()
                vendorOut(curConn, SIO_RESET, 0, ftdiChannelIndex)
                if (usbDebug) onLog("D2XX OPEN -> handle=$newHandle")
                val out = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(newHandle).array()
                FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_OK, out)
            }
        }

        if (openHandle.get() == 0 || handle != openHandle.get()) {
            return FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_INVALID_HANDLE)
        }

        return when (cmd) {
            FtdiD2xxProtocol.CMD_CLOSE -> {
                openHandle.set(0)
                purgeGen.incrementAndGet()
                ring.purge()
                ring.wakeAll()
                if (usbDebug) onLog("D2XX CLOSE")
                FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_OK)
            }
            FtdiD2xxProtocol.CMD_RESET -> synchronized(usbIoLock) {
                val curConn = connection ?: return@synchronized FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_DEVICE_NOT_FOUND)
                val rc = vendorOut(curConn, SIO_RESET, 0, ftdiChannelIndex)
                if (rc >= 0 && flags == 0) {
                    purgeGen.incrementAndGet()
                    ring.purge()
                }
                FtdiD2xxProtocol.buildResponse(if (rc >= 0) FtdiD2xxProtocol.FT_OK else FtdiD2xxProtocol.FT_IO_ERROR)
            }
            FtdiD2xxProtocol.CMD_PURGE -> synchronized(usbIoLock) {
                val curConn = connection ?: return@synchronized FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_DEVICE_NOT_FOUND)
                val mask = if (payload.size >= 4) pb.int else 3
                var ok = true
                if ((mask and FtdiD2xxProtocol.FT_PURGE_RX) != 0) {
                    purgeGen.incrementAndGet()
                    if (vendorOut(curConn, SIO_RESET, SIO_RESET_PURGE_RX, ftdiChannelIndex) < 0) ok = false
                    purgeGen.incrementAndGet()
                    ring.purge()
                }
                if ((mask and FtdiD2xxProtocol.FT_PURGE_TX) != 0) {
                    if (vendorOut(curConn, SIO_RESET, SIO_RESET_PURGE_TX, ftdiChannelIndex) < 0) ok = false
                }
                if (usbDebug) onLog("D2XX PURGE mask=$mask")
                FtdiD2xxProtocol.buildResponse(if (ok) FtdiD2xxProtocol.FT_OK else FtdiD2xxProtocol.FT_IO_ERROR)
            }
            FtdiD2xxProtocol.CMD_SET_BAUD -> synchronized(usbIoLock) {
                val curConn = connection ?: return@synchronized FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_DEVICE_NOT_FOUND)
                val baud = if (payload.size >= 4) pb.int else 9600
                val (wVal, wIdxRaw) = FtdiD2xxProtocol.encodeBaudDivisor(baud)
                val wIdx = if (ftdiChannelIndex > 1) {
                    ((wIdxRaw and 0x01) shl 8) or (ftdiChannelIndex and 0xFF)
                } else {
                    wIdxRaw
                }
                val rc = vendorOut(curConn, SIO_SET_BAUDRATE, wVal, wIdx)
                if (usbDebug) onLog("D2XX SET_BAUD $baud (wVal=0x%04x wIdx=0x%04x) rc=$rc".format(wVal, wIdx))
                FtdiD2xxProtocol.buildResponse(if (rc >= 0) FtdiD2xxProtocol.FT_OK else FtdiD2xxProtocol.FT_IO_ERROR)
            }
            FtdiD2xxProtocol.CMD_SET_DIVISOR -> synchronized(usbIoLock) {
                val curConn = connection ?: return@synchronized FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_DEVICE_NOT_FOUND)
                val div = if (payload.size >= 2) (pb.short.toInt() and 0xFFFF) else 0
                val wIdx = if (ftdiChannelIndex > 1) ftdiChannelIndex else 0
                val rc = vendorOut(curConn, SIO_SET_BAUDRATE, div, wIdx)
                if (usbDebug) onLog("D2XX SET_DIVISOR $div rc=$rc")
                FtdiD2xxProtocol.buildResponse(if (rc >= 0) FtdiD2xxProtocol.FT_OK else FtdiD2xxProtocol.FT_IO_ERROR)
            }
            FtdiD2xxProtocol.CMD_SET_DATA -> synchronized(usbIoLock) {
                if (payload.size < 3) return@synchronized FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_INVALID_PARAMETER)
                val curConn = connection ?: return@synchronized FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_DEVICE_NOT_FOUND)
                val bits = payload[0].toInt() and 0xFF
                val stopBits = payload[1].toInt() and 0xFF
                val parity = payload[2].toInt() and 0xFF
                val wVal = (bits and 0xFF) or
                    ((parity and 0x07) shl 8) or
                    (if (stopBits == 2) (2 shl 11) else 0)
                lastDataWordValue = wVal
                val rc = vendorOut(curConn, SIO_SET_DATA, wVal, ftdiChannelIndex)
                if (usbDebug) onLog("D2XX SET_DATA bits=$bits stop=$stopBits parity=$parity rc=$rc")
                FtdiD2xxProtocol.buildResponse(if (rc >= 0) FtdiD2xxProtocol.FT_OK else FtdiD2xxProtocol.FT_IO_ERROR)
            }
            FtdiD2xxProtocol.CMD_SET_FLOW -> synchronized(usbIoLock) {
                if (payload.size < 4) return@synchronized FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_INVALID_PARAMETER)
                val curConn = connection ?: return@synchronized FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_DEVICE_NOT_FOUND)
                val flow = pb.short.toInt() and 0xFFFF
                val xon = pb.get().toInt() and 0xFF
                val xoff = pb.get().toInt() and 0xFF
                val wVal = if (flow == 0x0400) ((xoff shl 8) or xon) else 0
                val flowIndex = flow or (if (ftdiChannelIndex > 1) ftdiChannelIndex else 0)
                val rc = vendorOut(curConn, SIO_SET_FLOW_CTRL, wVal, flowIndex)
                if (usbDebug) onLog("D2XX SET_FLOW 0x%04x rc=$rc".format(flow))
                FtdiD2xxProtocol.buildResponse(if (rc >= 0) FtdiD2xxProtocol.FT_OK else FtdiD2xxProtocol.FT_IO_ERROR)
            }
            FtdiD2xxProtocol.CMD_SET_MODEM_CTRL -> synchronized(usbIoLock) {
                if (payload.size < 2) return@synchronized FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_INVALID_PARAMETER)
                val curConn = connection ?: return@synchronized FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_DEVICE_NOT_FOUND)
                val op = payload[0].toInt() and 0xFF
                val state = payload[1].toInt() and 0xFF
                val rc = when (op) {
                    1 -> vendorOut(curConn, SIO_SET_MODEM_CTRL, if (state != 0) 0x0101 else 0x0100, ftdiChannelIndex)
                    2 -> vendorOut(curConn, SIO_SET_MODEM_CTRL, if (state != 0) 0x0202 else 0x0200, ftdiChannelIndex)
                    3 -> {
                        val breakVal = if (state != 0) (lastDataWordValue or 0x4000) else (lastDataWordValue and 0x4000.inv())
                        lastDataWordValue = breakVal
                        vendorOut(curConn, SIO_SET_DATA, breakVal, ftdiChannelIndex)
                    }
                    else -> -1
                }
                if (usbDebug) onLog("D2XX MODEM op=$op state=$state rc=$rc")
                FtdiD2xxProtocol.buildResponse(if (rc >= 0) FtdiD2xxProtocol.FT_OK else FtdiD2xxProtocol.FT_IO_ERROR)
            }
            FtdiD2xxProtocol.CMD_SET_LATENCY -> synchronized(usbIoLock) {
                if (payload.isEmpty()) return@synchronized FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_INVALID_PARAMETER)
                val timer = payload[0].toInt() and 0xFF
                if (timer == 0) return@synchronized FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_INVALID_PARAMETER)
                val curConn = connection ?: return@synchronized FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_DEVICE_NOT_FOUND)
                val rc = vendorOut(curConn, SIO_SET_LATENCY_TIMER, timer, ftdiChannelIndex)
                if (rc >= 0) currentLatencyMs = timer
                if (usbDebug) onLog("D2XX SET_LATENCY $timer ms rc=$rc")
                FtdiD2xxProtocol.buildResponse(if (rc >= 0) FtdiD2xxProtocol.FT_OK else FtdiD2xxProtocol.FT_IO_ERROR)
            }
            FtdiD2xxProtocol.CMD_GET_LATENCY -> synchronized(usbIoLock) {
                val curConn = connection ?: return@synchronized FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_DEVICE_NOT_FOUND)
                val buf = ByteArray(1)
                val rc = curConn.controlTransfer(FTDI_IN_REQTYPE, SIO_GET_LATENCY_TIMER, 0, ftdiChannelIndex, buf, 1, 1000)
                if (rc >= 1) lastUsbActivityMs = SystemClock.elapsedRealtime()
                val timer = if (rc >= 1) buf[0] else currentLatencyMs.toByte()
                FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_OK, byteArrayOf(timer))
            }
            FtdiD2xxProtocol.CMD_SET_CHARS -> synchronized(usbIoLock) {
                if (payload.size < 4) return@synchronized FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_INVALID_PARAMETER)
                val curConn = connection ?: return@synchronized FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_DEVICE_NOT_FOUND)
                val evCh = payload[0].toInt() and 0xFF
                val evEn = payload[1].toInt() and 0xFF
                val erCh = payload[2].toInt() and 0xFF
                val erEn = payload[3].toInt() and 0xFF
                val rc1 = vendorOut(curConn, SIO_SET_EVENT_CHAR, evCh or (if (evEn != 0) 0x0100 else 0), ftdiChannelIndex)
                val rc2 = vendorOut(curConn, SIO_SET_ERROR_CHAR, erCh or (if (erEn != 0) 0x0100 else 0), ftdiChannelIndex)
                FtdiD2xxProtocol.buildResponse(if (rc1 >= 0 && rc2 >= 0) FtdiD2xxProtocol.FT_OK else FtdiD2xxProtocol.FT_IO_ERROR)
            }
            FtdiD2xxProtocol.CMD_SET_BITMODE -> synchronized(usbIoLock) {
                if (payload.size < 2) return@synchronized FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_INVALID_PARAMETER)
                val curConn = connection ?: return@synchronized FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_DEVICE_NOT_FOUND)
                val mask = payload[0].toInt() and 0xFF
                val enable = payload[1].toInt() and 0xFF
                val rc = vendorOut(curConn, SIO_SET_BITMODE, mask or (enable shl 8), ftdiChannelIndex)
                if (rc >= 0) currentBitMode = enable
                FtdiD2xxProtocol.buildResponse(if (rc >= 0) FtdiD2xxProtocol.FT_OK else FtdiD2xxProtocol.FT_IO_ERROR)
            }
            FtdiD2xxProtocol.CMD_GET_BITMODE -> synchronized(usbIoLock) {
                val curConn = connection ?: return@synchronized FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_DEVICE_NOT_FOUND)
                val buf = ByteArray(1)
                val rc = curConn.controlTransfer(FTDI_IN_REQTYPE, SIO_READ_PINS, 0, ftdiChannelIndex, buf, 1, 1000)
                if (rc >= 1) {
                    lastUsbActivityMs = SystemClock.elapsedRealtime()
                    FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_OK, byteArrayOf(buf[0]))
                } else {
                    FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_IO_ERROR)
                }
            }
            FtdiD2xxProtocol.CMD_GET_MODEM_STATUS -> synchronized(usbIoLock) {
                val curConn = connection ?: return@synchronized FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_DEVICE_NOT_FOUND)
                val buf = ByteArray(2)
                val rc = curConn.controlTransfer(FTDI_IN_REQTYPE, SIO_POLL_MODEM_STATUS, 0, ftdiChannelIndex, buf, 2, 1000)
                val ms = if (rc >= 2) {
                    lastUsbActivityMs = SystemClock.elapsedRealtime()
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
            FtdiD2xxProtocol.CMD_GET_QUEUE_STATUS -> {
                val rxCount = ring.count()
                val out = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN)
                    .putInt(rxCount)
                    .array()
                FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_OK, out)
            }
            FtdiD2xxProtocol.CMD_SET_TIMEOUTS -> {
                if (payload.size < 8) return FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_INVALID_PARAMETER)
                pb.int // readTimeoutMs
                val wt = pb.int
                writeTimeoutMs = if (wt <= 0) 2000 else wt.coerceIn(200, 30_000)
                FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_OK)
            }
            FtdiD2xxProtocol.CMD_READ -> {
                if (payload.size < 8) return FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_INVALID_PARAMETER)
                if (connection == null || openHandle.get() != handle) {
                    return FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_DEVICE_NOT_FOUND)
                }
                val minBytes = pb.int.coerceIn(0, 65536)
                val timeoutMs = pb.int.coerceIn(0, 60_000)
                val maxFetchBytes = if (payload.size >= 12) {
                    pb.int.coerceIn(minBytes, 65536)
                } else {
                    minBytes
                }
                val data = ring.read(minBytes, maxFetchBytes, timeoutMs) {
                    running.get() && connection != null && openHandle.get() == handle
                }
                if (data.isEmpty() && (connection == null || openHandle.get() != handle)) {
                    return FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_DEVICE_NOT_FOUND)
                }
                if (usbDebug && data.isNotEmpty()) {
                    onLog(HidBrokerProtocol.formatHexDump("D2XX READ", data))
                }
                FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_OK, data)
            }
            FtdiD2xxProtocol.CMD_WRITE -> synchronized(usbIoLock) {
                val curConn = connection ?: return@synchronized FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_DEVICE_NOT_FOUND)
                val outEp = epOut ?: return@synchronized FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_IO_ERROR)
                lastUsbActivityMs = SystemClock.elapsedRealtime()
                var sent = 0
                val timeout = writeTimeoutMs
                while (sent < payload.size) {
                    val chunkLen = minOf(payload.size - sent, 4096)
                    val n = curConn.bulkTransfer(outEp, payload, sent, chunkLen, timeout)
                    if (n <= 0) break
                    sent += n
                }
                if (sent > 0) lastUsbActivityMs = SystemClock.elapsedRealtime()
                if (usbDebug && payload.isNotEmpty()) {
                    onLog(HidBrokerProtocol.formatHexDump("D2XX WRITE($sent)", payload))
                }
                val out = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(sent).array()
                FtdiD2xxProtocol.buildResponse(if (sent == payload.size) FtdiD2xxProtocol.FT_OK else FtdiD2xxProtocol.FT_IO_ERROR, out)
            }
            FtdiD2xxProtocol.CMD_READ_EE -> synchronized(usbIoLock) {
                if (payload.size < 4) return@synchronized FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_INVALID_PARAMETER)
                val wordOff = pb.int
                val word = readEepromWord(wordOff)
                    ?: return@synchronized FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_IO_ERROR)
                if (usbDebug) onLog("D2XX READ_EE[0x%02x]=0x%04x".format(wordOff, word))
                val out = ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN).putShort(word.toShort()).array()
                FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_OK, out)
            }
            FtdiD2xxProtocol.CMD_WAIT_EVENT -> {
                if (payload.size < 8) return FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_INVALID_PARAMETER)
                val wantMask = pb.int
                val timeoutMs = pb.int.coerceIn(10, 1000)
                val matched = ring.waitForEvent(wantMask, timeoutMs) {
                    running.get() && connection != null && openHandle.get() == handle
                }
                val out = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(matched).array()
                FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_OK, out)
            }
            else -> FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_NOT_SUPPORTED)
        }
    }

    private fun vendorOut(conn: UsbDeviceConnection, request: Int, value: Int, index: Int): Int {
        lastUsbActivityMs = SystemClock.elapsedRealtime()
        val rc = conn.controlTransfer(FTDI_OUT_REQTYPE, request, value, index, null, 0, 1000)
        if (rc >= 0) lastUsbActivityMs = SystemClock.elapsedRealtime()
        return rc
    }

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
    val overrunDrops = AtomicLong(0)

    fun count(): Int = synchronized(ringLock) { ringCount }

    fun freeSpace(): Int = synchronized(ringLock) { capacity - ringCount }

    fun waitForSpace(
        needed: Int,
        timeoutMs: Long,
        isRunning: () -> Boolean = { true },
    ): Boolean {
        val want = needed.coerceIn(1, capacity)
        val deadlineNs = System.nanoTime() + timeoutMs.coerceAtLeast(0L) * 1_000_000L
        synchronized(ringLock) {
            while ((capacity - ringCount) < want && isRunning()) {
                val remNs = deadlineNs - System.nanoTime()
                if (remNs <= 0L) return false
                val waitMs = minOf((remNs + 999_999L) / 1_000_000L, 20L)
                ringLock.wait(waitMs)
            }
            return (capacity - ringCount) >= want
        }
    }

    fun append(data: ByteArray): Int {
        if (data.isEmpty()) return 0
        synchronized(ringLock) {
            var srcOff = 0
            var len = data.size
            var dropped = 0
            if (len >= capacity) {
                dropped = ringCount + (len - capacity)
                srcOff = len - capacity
                len = capacity
                head = 0
                tail = 0
                ringCount = 0
            } else if (ringCount + len > capacity) {
                dropped = ringCount + len - capacity
                head = (head + dropped) % capacity
                ringCount -= dropped
            }
            if (dropped > 0) {
                overrunDrops.addAndGet(dropped.toLong())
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
            return dropped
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
        val deadlineNs = System.nanoTime() + timeoutMs.coerceIn(0, 60_000) * 1_000_000L
        synchronized(ringLock) {
            while (ringCount < targetMin && isRunning()) {
                val remNs = deadlineNs - System.nanoTime()
                if (remNs <= 0L) break
                val waitMs = minOf((remNs + 999_999L) / 1_000_000L, 50L)
                ringLock.wait(waitMs)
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
            ringLock.notifyAll()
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
        val deadlineNs = System.nanoTime() + timeoutMs.coerceIn(1, 60_000) * 1_000_000L
        synchronized(ringLock) {
            while (isRunning()) {
                val cur = (if (ringCount > 0) FtdiD2xxProtocol.FT_EVENT_RXCHAR else 0) or eventDWord
                val matched = cur and wantMask
                if (matched != 0) {
                    eventDWord = eventDWord and matched.inv()
                    return matched
                }
                val remNs = deadlineNs - System.nanoTime()
                if (remNs <= 0L) break
                val waitMs = minOf((remNs + 999_999L) / 1_000_000L, 50L)
                ringLock.wait(waitMs)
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
