package io.github.trespssr.vagwine.usb

import android.content.Context
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.hardware.usb.UsbRequest
import android.os.Process
import android.os.SystemClock
import io.github.trespssr.vagwine.model.DiagnosticPreset
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class HidBrokerUsbTransport {
    private val lifecycleLock = Any()
    private val usbIoLock = Any()
    private val clientFdLock = Any()
    private val running = AtomicBoolean(false)
    private val readerGen = AtomicInteger(0)
    private val keepaliveGen = AtomicInteger(0)
    @Volatile
    private var lastUsbActivityMs: Long = SystemClock.elapsedRealtime()
    @Volatile
    private var loopbackMode: Boolean = false
    @Volatile
    private var currentDevice: UsbDevice? = null
    @Volatile
    private var connection: UsbDeviceConnection? = null
    @Volatile
    private var hidInterface: UsbInterface? = null
    @Volatile
    private var epIn: UsbEndpoint? = null
    @Volatile
    private var epOut: UsbEndpoint? = null
    @Volatile
    private var serverFd: Int = -1
    @Volatile
    private var socketPath: String? = null
    @Volatile
    private var acceptThread: Thread? = null
    @Volatile
    private var readerThread: Thread? = null
    @Volatile
    private var keepaliveThread: Thread? = null
    private val dataClientFds = CopyOnWriteArrayList<Int>()
    private val allClientFds = CopyOnWriteArrayList<Int>()
    private val clientThreads = CopyOnWriteArrayList<Thread>()
    private val activeRequests = CopyOnWriteArrayList<UsbRequest>()
    @Volatile
    private var onUnexpectedDisconnect: ((String) -> Unit)? = null

    @Volatile
    private var vendorId: Int = 0x0483
    @Volatile
    private var productId: Int = 0xA0CB
    @Volatile
    private var bcdDevice: Int = 0x0100
    @Volatile
    private var manufacturerName: String = "Android USB"
    @Volatile
    private var productName: String = "USB HID Interface"
    @Volatile
    private var serialNumber: String = "0001"
    @Volatile
    private var reportDescriptor: ByteArray = DEFAULT_HEX_V2_RDESC
    @Volatile
    private var rdescMeta: HidReportDescriptorMeta =
        UsbDescriptorHelper.parseHidReportDescriptorMeta(DEFAULT_HEX_V2_RDESC)

    val activeSocketPath: String?
        get() = if (running.get()) socketPath else null

    fun currentDeviceId(): Int? = synchronized(usbIoLock) { currentDevice?.deviceId }

    fun start(
        context: Context,
        device: UsbDevice,
        sockPath: String,
        diagnosticPreset: DiagnosticPreset,
        onUnexpectedDisconnect: ((String) -> Unit)? = null,
        onLog: (String) -> Unit,
    ): Boolean = synchronized(lifecycleLock) {
        if (running.get()) return true
        this.onUnexpectedDisconnect = onUnexpectedDisconnect
        val manager = context.getSystemService(UsbManager::class.java) ?: return false
        if (!manager.hasPermission(device)) {
            onLog("USB HID permission not granted for ${device.deviceName}")
            return false
        }

        val intf = findHidInterface(device) ?: run {
            onLog("No USB HID interface found on ${device.deviceName}")
            return false
        }

        val conn = manager.openDevice(device) ?: run {
            onLog("Failed to open HID USB device ${device.deviceName}")
            return false
        }
        if (!conn.claimInterface(intf, true)) {
            onLog("Failed to claim HID interface ${intf.id}")
            conn.close()
            return false
        }

        loopbackMode = false
        vendorId = device.vendorId
        productId = device.productId
        productName = device.productName?.takeIf { it.isNotBlank() } ?: "USB HID Interface"

        val (inEp, outEp) = findInterruptEndpoints(intf)
        populateDeviceMetadata(device, conn, intf, onLog)

        currentDevice = device
        connection = conn
        hidInterface = intf
        epIn = inEp
        epOut = outEp
        lastUsbActivityMs = SystemClock.elapsedRealtime()

        if (!bindAndLaunchServer(sockPath, diagnosticPreset, onLog)) {
            stop()
            return false
        }

        startReaderLoop(conn, inEp, diagnosticPreset == DiagnosticPreset.USB_HID_SERIAL, onLog)
        startKeepaliveLoop(conn, onLog)

        onLog(
            "HID socket bridge active: %04x:%04x rdesc=%dB reportIds=%s sock=%s".format(
                vendorId,
                productId,
                reportDescriptor.size,
                rdescMeta.usesReportIds,
                sockPath,
            ),
        )
        return true
    }

    fun onDeviceDetached(onLog: (String) -> Unit) = synchronized(lifecycleLock) {
        if (!running.get() || connection == null) return
        // Join readerThread/keepaliveThread before closing any dataClientFds so no thread holds them.
        releaseUsbConnectionOnly()
        val dataToClose: List<Int>
        synchronized(clientFdLock) {
            dataToClose = dataClientFds.toList()
            dataClientFds.clear()
            allClientFds.removeAll(dataToClose.toSet())
            // Wake control client threads under clientFdLock without closing their FDs underneath them;
            // handleClientAsync closes its own FD cleanly on exit.
            allClientFds.forEach { NativePty.shutdownFd(it) }
        }
        dataToClose.forEach { fd ->
            NativePty.shutdownFd(fd)
            NativePty.closeFd(fd)
        }
        onLog("USB HID device detached; locked out for this session (restart required)")
    }

    private fun joinThreadQuietly(t: Thread?, timeoutMs: Long = 2_200L) {
        if (t != null && t !== Thread.currentThread() && t.isAlive) {
            runCatching { t.interrupt() }
            runCatching { t.join(timeoutMs) }
        }
    }

    private fun releaseUsbConnectionOnly() {
        readerGen.incrementAndGet()
        keepaliveGen.incrementAndGet()
        val rThread = readerThread
        val kThread = keepaliveThread
        readerThread = null
        keepaliveThread = null
        activeRequests.forEach { req ->
            runCatching { req.cancel() }
        }
        joinThreadQuietly(rThread)
        joinThreadQuietly(kThread)
        activeRequests.forEach { req ->
            runCatching { req.close() }
        }
        activeRequests.clear()
        synchronized(usbIoLock) {
            hidInterface?.let { prevIntf -> runCatching { connection?.releaseInterface(prevIntf) } }
            runCatching { connection?.close() }
            currentDevice = null
            hidInterface = null
            epIn = null
            epOut = null
            connection = null
        }
    }

    private fun findInterruptEndpoints(intf: UsbInterface): Pair<UsbEndpoint?, UsbEndpoint?> {
        var inEp: UsbEndpoint? = null
        var outEp: UsbEndpoint? = null
        for (i in 0 until intf.endpointCount) {
            val ep = intf.getEndpoint(i)
            if (ep.direction == UsbConstants.USB_DIR_IN && ep.type == UsbConstants.USB_ENDPOINT_XFER_INT) {
                if (inEp == null) inEp = ep
            } else if (ep.direction == UsbConstants.USB_DIR_OUT && ep.type == UsbConstants.USB_ENDPOINT_XFER_INT) {
                if (outEp == null) outEp = ep
            }
        }
        return inEp to outEp
    }

    private fun populateDeviceMetadata(
        device: UsbDevice,
        conn: UsbDeviceConnection,
        intf: UsbInterface,
        onLog: (String) -> Unit,
    ) {
        val raw = conn.rawDescriptors
        vendorId = device.vendorId
        productId = device.productId
        bcdDevice = UsbDescriptorHelper.parseBcdDevice(raw) ?: 0x0100
        manufacturerName = runCatching { device.manufacturerName }.getOrNull()?.takeIf { it.isNotBlank() }
            ?: UsbDescriptorHelper.readUsbStringDescriptor(conn, raw, 14)
            ?: "Android USB"
        productName = runCatching { device.productName }.getOrNull()?.takeIf { it.isNotBlank() }
            ?: UsbDescriptorHelper.readUsbStringDescriptor(conn, raw, 15)
            ?: "USB HID Interface"
        serialNumber = runCatching { device.serialNumber }.getOrNull()?.takeIf { it.isNotBlank() }
            ?: UsbDescriptorHelper.readUsbStringDescriptor(conn, raw, 16)
            ?: "0001"

        val exactLen = UsbDescriptorHelper.parseHidReportDescriptorLength(raw, intf.id)
        var rdescBytes: ByteArray? = null
        var source = "fallback"
        if (exactLen != null) {
            val buf = ByteArray(exactLen)
            val len = conn.controlTransfer(0x81, 0x06, 0x2200, intf.id, buf, buf.size, 2000)
            if (len > 0) {
                rdescBytes = buf.copyOf(len)
                source = "exact($exactLen)"
            }
        }
        if (rdescBytes == null) {
            val buf = ByteArray(4096)
            val len = conn.controlTransfer(0x81, 0x06, 0x2200, intf.id, buf, buf.size, 2000)
            if (len > 0) {
                rdescBytes = buf.copyOf(len)
                source = "4k"
            }
        }
        reportDescriptor = rdescBytes ?: DEFAULT_HEX_V2_RDESC
        rdescMeta = UsbDescriptorHelper.parseHidReportDescriptorMeta(reportDescriptor)
        onLog(
            "HID metadata %04x:%04x bcd=0x%04x mfg='%s' prod='%s' ser='%s' rdesc=%dB(%s) reportIds=%s".format(
                vendorId,
                productId,
                bcdDevice,
                manufacturerName,
                productName,
                serialNumber,
                reportDescriptor.size,
                source,
                rdescMeta.usesReportIds,
            ),
        )
    }

    private fun startReaderLoop(
        conn: UsbDeviceConnection,
        inEp: UsbEndpoint?,
        usbDebug: Boolean,
        onLog: (String) -> Unit,
    ) {
        if (inEp == null) return
        val gen = readerGen.incrementAndGet()
        val pktSize = inEp.maxPacketSize.coerceAtLeast(1)
        readerThread = Thread({
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY) }
            val frameBuf = ByteArray(2 + pktSize)
            val reqMap = LinkedHashMap<UsbRequest, ByteBuffer>()
            try {
                repeat(8) {
                    val req = UsbRequest()
                    if (req.initialize(conn, inEp)) {
                        val buf = ByteBuffer.allocateDirect(pktSize)
                        if (req.queue(buf)) {
                            reqMap[req] = buf
                            activeRequests += req
                        } else {
                            runCatching { req.close() }
                        }
                    } else {
                        runCatching { req.close() }
                    }
                }

                if (reqMap.isNotEmpty()) {
                    var nullCount = 0
                    while (running.get() && readerGen.get() == gen) {
                        val t0 = SystemClock.elapsedRealtime()
                        val completed = try {
                            conn.requestWait(250L)
                        } catch (_: TimeoutException) {
                            continue
                        } catch (_: Throwable) {
                            null
                        }
                        if (!running.get() || readerGen.get() != gen) break
                        if (completed == null) {
                            nullCount++
                            if (SystemClock.elapsedRealtime() - t0 < 5L) {
                                Thread.sleep(20)
                            }
                            if (nullCount >= 10) {
                                onLog("USB HID Interrupt IN requestWait failed repeatedly; disconnecting session cable")
                                onUnexpectedDisconnect?.invoke("USB HID Interrupt IN disconnected")
                                break
                            }
                            continue
                        }
                        nullCount = 0
                        val buf = reqMap[completed] ?: continue
                        val n = buf.position().coerceIn(0, minOf(pktSize, 65535))
                        if (n > 0) {
                            if (!running.get() || readerGen.get() != gen) break
                            buf.rewind()
                            buf.get(frameBuf, 2, n)
                            lastUsbActivityMs = SystemClock.elapsedRealtime()
                        }
                        buf.clear()
                        if (!running.get() || readerGen.get() != gen) break
                        val requeued = completed.queue(buf)
                        if (n > 0) {
                            frameBuf[0] = (n and 0xFF).toByte()
                            frameBuf[1] = ((n ushr 8) and 0xFF).toByte()
                            forwardInputReport(frameBuf, 2 + n)
                            if (usbDebug) {
                                onLog(HidBrokerProtocol.formatHexDump("HID IN", frameBuf.copyOfRange(2, 2 + n)))
                            }
                        }
                        if (!requeued) {
                            reqMap.remove(completed)
                            activeRequests.remove(completed)
                            runCatching { completed.close() }
                            onLog("USB HID failed to re-queue Interrupt IN request (remaining=${reqMap.size})")
                            if (reqMap.isEmpty()) {
                                if (running.get() && readerGen.get() == gen) {
                                    onUnexpectedDisconnect?.invoke("USB HID Interrupt IN re-queue failed")
                                }
                                break
                            }
                        }
                    }
                    return@Thread
                }

                onLog("UsbRequest unavailable on Interrupt IN; falling back to backed-off bulkTransfer")
                val pktBuf = ByteArray(pktSize)
                var fastErrCount = 0
                while (running.get() && readerGen.get() == gen) {
                    val t0 = SystemClock.elapsedRealtime()
                    val n = conn.bulkTransfer(inEp, pktBuf, pktBuf.size, 250)
                    if (n > 0) {
                        fastErrCount = 0
                        lastUsbActivityMs = SystemClock.elapsedRealtime()
                        val frameLen = HidBrokerProtocol.encodeDataFrameInto(pktBuf, n, frameBuf)
                        forwardInputReport(frameBuf, frameLen)
                        if (usbDebug) {
                            onLog(HidBrokerProtocol.formatHexDump("HID IN", frameBuf.copyOfRange(2, frameLen)))
                        }
                    } else if (n < 0) {
                        if (!running.get() || readerGen.get() != gen) break
                        if (SystemClock.elapsedRealtime() - t0 < 5L) {
                            fastErrCount++
                            if (fastErrCount >= 20) {
                                onLog("USB HID Interrupt IN fallback failed repeatedly; assuming device disconnect")
                                onUnexpectedDisconnect?.invoke("USB HID Interrupt IN error")
                                break
                            }
                            Thread.sleep(if (fastErrCount >= 5) 50L else 20L)
                        } else {
                            fastErrCount = 0
                        }
                    }
                }
            } catch (_: InterruptedException) {
                // Clean shutdown requested
            } catch (t: Throwable) {
                if (running.get() && readerGen.get() == gen) {
                    onLog("USB HID reader loop error: ${t.message}")
                    onUnexpectedDisconnect?.invoke("USB HID reader error: ${t.message}")
                }
            } finally {
                reqMap.keys.forEach { req ->
                    activeRequests.remove(req)
                    runCatching { req.cancel() }
                    runCatching { req.close() }
                }
            }
        }, "vagwine-hid-in-$gen").apply { isDaemon = true; start() }
    }

    private fun forwardInputReport(frame: ByteArray, length: Int) {
        for (clientFd in dataClientFds) {
            // Safe without clientFdLock: dataClientFds are only closed by readerThread itself or
            // after releaseUsbConnectionOnly() has joined readerThread.
            val written = NativePty.writeAll(clientFd, frame, 0, length, 200)
            if (written < 0) {
                closeClient(clientFd)
            }
        }
    }

    private fun startKeepaliveLoop(
        conn: UsbDeviceConnection,
        onLog: (String) -> Unit,
    ) {
        val gen = keepaliveGen.incrementAndGet()
        keepaliveThread = Thread({
            val statusBuf = ByteArray(2)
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
                            else conn.controlTransfer(0x80, 0x00, 0, 0, statusBuf, statusBuf.size, 1000)
                        }
                    }.getOrDefault(-1)
                    if (rc >= 0) {
                        lastUsbActivityMs = SystemClock.elapsedRealtime()
                        warnLogged = false
                    } else if (!warnLogged) {
                        warnLogged = true
                        onLog("USB HID keepalive GET_STATUS returned $rc")
                    }
                }
            }
        }, "vagwine-hid-keepalive-$gen").apply { isDaemon = true; start() }
    }

    fun startLoopbackTestServer(
        sockPath: String,
        vid: Int = 0x0483,
        pid: Int = 0xA0CB,
        name: String = "USB HID Test Loopback",
        onLog: (String) -> Unit,
    ): Boolean = synchronized(lifecycleLock) {
        if (running.get()) return true
        loopbackMode = true
        vendorId = vid
        productId = pid
        bcdDevice = 0x0100
        manufacturerName = "Test"
        productName = name
        serialNumber = "LOOP0001"
        reportDescriptor = DEFAULT_HEX_V2_RDESC
        rdescMeta = UsbDescriptorHelper.parseHidReportDescriptorMeta(reportDescriptor)
        return bindAndLaunchServer(sockPath, DiagnosticPreset.USB_HID_SERIAL, onLog)
    }

    private fun bindAndLaunchServer(
        sockPath: String,
        diagnosticPreset: DiagnosticPreset,
        onLog: (String) -> Unit,
    ): Boolean {
        File(sockPath).parentFile?.mkdirs()
        val fd = NativePty.bindUnixServer(sockPath)
        if (fd < 0) {
            onLog("Failed to bind HID Unix socket at $sockPath (errno=$fd)")
            return false
        }
        serverFd = fd
        socketPath = sockPath
        running.set(true)
        val usbDebug = diagnosticPreset == DiagnosticPreset.USB_HID_SERIAL

        acceptThread = Thread({
            while (running.get()) {
                val clientFd = NativePty.acceptUnixClient(fd, 250)
                if (clientFd >= 0) {
                    val accepted = synchronized(clientFdLock) {
                        if (!running.get()) {
                            false
                        } else {
                            allClientFds += clientFd
                            true
                        }
                    }
                    if (!accepted) {
                        NativePty.closeFd(clientFd)
                        break
                    }
                    handleClientAsync(clientFd, usbDebug, onLog)
                } else if (clientFd == -11 || clientFd == -4) {
                    continue // EAGAIN timeout / EINTR
                } else {
                    if (running.get()) {
                        onLog("HID accept loop stopped (errno=$clientFd)")
                    }
                    break
                }
            }
        }, "vagwine-hid-accept").apply { isDaemon = true; start() }

        return true
    }

    private fun handleClientAsync(
        clientFd: Int,
        usbDebug: Boolean,
        onLog: (String) -> Unit,
    ) {
        lateinit var t: Thread
        t = Thread({
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY) }
            var keepOpenAsDataClient = false
            try {
                val roleBuf = ByteArray(1)
                val r = NativePty.readExact(clientFd, roleBuf, 0, 1, 2000)
                if (r != 1) {
                    return@Thread
                }
                val ack = byteArrayOf(HidBrokerProtocol.ROLE_ACK)
                if (NativePty.writeAll(clientFd, ack, 0, 1) != 1) {
                    return@Thread
                }

                if (roleBuf[0] == HidBrokerProtocol.ROLE_DATA) {
                    keepOpenAsDataClient = synchronized(clientFdLock) {
                        if (!running.get() || (!loopbackMode && connection == null) || clientFd !in allClientFds) {
                            false
                        } else {
                            dataClientFds += clientFd
                            true
                        }
                    }
                    return@Thread
                }

                if (roleBuf[0] != HidBrokerProtocol.ROLE_CONTROL) {
                    return@Thread
                }

                val hdr = ByteArray(5)
                val logSlot = arrayOfNulls<String>(1)
                while (running.get()) {
                    val hn = NativePty.readExact(clientFd, hdr, 0, 5, 250)
                    if (hn == -110) continue // ETIMEDOUT
                    if (hn <= 0) break

                    val op = HidBrokerProtocol.decodeRpcRequestOp(hdr)
                    val arg = HidBrokerProtocol.decodeRpcRequestArg(hdr)
                    if (arg < 0 || arg > 4096) {
                        val errResp = HidBrokerProtocol.encodeRpcResponse(-22)
                        NativePty.writeAll(clientFd, errResp, 0, errResp.size)
                        break
                    }
                    logSlot[0] = null
                    val response = when (op) {
                        HidBrokerProtocol.OP_GET_INFO -> HidBrokerProtocol.encodeRpcResponse(
                            0,
                            HidBrokerProtocol.encodeRawInfo(vendorId, productId),
                        )
                        HidBrokerProtocol.OP_GET_RDESC -> HidBrokerProtocol.encodeRpcResponse(
                            reportDescriptor.size,
                            reportDescriptor,
                        )
                        HidBrokerProtocol.OP_GET_NAME -> HidBrokerProtocol.encodeRpcResponse(
                            0,
                            productName.toByteArray(Charsets.UTF_8),
                        )
                        HidBrokerProtocol.OP_GET_MANUFACTURER -> HidBrokerProtocol.encodeRpcResponse(
                            0,
                            manufacturerName.toByteArray(Charsets.UTF_8),
                        )
                        HidBrokerProtocol.OP_GET_SERIAL -> HidBrokerProtocol.encodeRpcResponse(
                            0,
                            serialNumber.toByteArray(Charsets.UTF_8),
                        )
                        HidBrokerProtocol.OP_GET_VERSION -> HidBrokerProtocol.encodeRpcResponse(
                            0,
                            HidBrokerProtocol.encodeVersion(bcdDevice),
                        )
                        HidBrokerProtocol.OP_WRITE_OUT -> handleWriteOut(clientFd, arg, usbDebug, logSlot)
                        HidBrokerProtocol.OP_SET_FEATURE -> handleSetFeature(clientFd, arg, usbDebug, logSlot)
                        HidBrokerProtocol.OP_GET_FEATURE -> handleGetFeature(clientFd, arg, usbDebug, logSlot)
                        else -> HidBrokerProtocol.encodeRpcResponse(-22) // EINVAL
                    }
                    if (NativePty.writeAll(clientFd, response, 0, response.size) != response.size) {
                        break
                    }
                    val logMsg = logSlot[0]
                    if (logMsg != null) {
                        logSlot[0] = null
                        onLog(logMsg)
                    }
                }
            } finally {
                if (!keepOpenAsDataClient) {
                    closeClient(clientFd)
                }
                clientThreads.remove(t)
            }
        }, "vagwine-hid-ctrl-$clientFd")
        t.isDaemon = true
        clientThreads += t
        t.start()
    }

    private fun handleWriteOut(
        clientFd: Int,
        length: Int,
        usbDebug: Boolean,
        logSlot: Array<String?>,
    ): ByteArray {
        val len = length.coerceIn(0, 4096)
        val payload = ByteArray(len)
        if (len > 0 && NativePty.readExact(clientFd, payload, 0, len, 2000) != len) {
            return HidBrokerProtocol.encodeRpcResponse(-5) // EIO
        }
        val sent = synchronized(usbIoLock) {
            val conn = connection ?: return@synchronized if (loopbackMode) len else -19
            val intf = hidInterface ?: return@synchronized -19
            lastUsbActivityMs = SystemClock.elapsedRealtime()
            val outEndpoint = epOut
            if (outEndpoint != null) {
                val maxPkt = outEndpoint.maxPacketSize.coerceAtLeast(1)
                var totalSent = 0
                val deadlineNs = System.nanoTime() + 1_000_000_000L
                while (totalSent < payload.size && running.get()) {
                    val remMs = ((deadlineNs - System.nanoTime()) + 999_999L) / 1_000_000L
                    if (remMs <= 0L) break
                    val chunk = minOf(payload.size - totalSent, maxPkt)
                    val chunkTimeoutMs = remMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                    val n = conn.bulkTransfer(outEndpoint, payload, totalSent, chunk, chunkTimeoutMs)
                    if (n < 0) {
                        return@synchronized -5
                    }
                    totalSent += n
                    if (n < chunk) break
                }
                if (totalSent < payload.size) -5 else totalSent
            } else {
                val reportId = UsbDescriptorHelper.normalizeControlOutReportId(payload, rdescMeta.usesReportIds)
                conn.controlTransfer(0x21, 0x09, 0x0200 or reportId, intf.id, payload, payload.size, 1000)
            }
        }
        if (usbDebug) logSlot[0] = HidBrokerProtocol.formatHexDump("HID OUT", payload)
        if (sent == -19) return HidBrokerProtocol.encodeRpcResponse(-19)
        return if (sent >= 0) {
            lastUsbActivityMs = SystemClock.elapsedRealtime()
            HidBrokerProtocol.encodeRpcResponse(sent)
        } else {
            HidBrokerProtocol.encodeRpcResponse(-5)
        }
    }

    private fun handleSetFeature(
        clientFd: Int,
        length: Int,
        usbDebug: Boolean,
        logSlot: Array<String?>,
    ): ByteArray {
        val len = length.coerceIn(0, 4096)
        val payload = ByteArray(len)
        if (len > 0 && NativePty.readExact(clientFd, payload, 0, len, 2000) != len) {
            return HidBrokerProtocol.encodeRpcResponse(-5)
        }
        val (reportId, wirePayload) = UsbDescriptorHelper.normalizeFeatureOutPayload(payload, rdescMeta)
        val rc = synchronized(usbIoLock) {
            val conn = connection ?: return@synchronized if (loopbackMode) len else -19
            val intf = hidInterface ?: return@synchronized -19
            lastUsbActivityMs = SystemClock.elapsedRealtime()
            conn.controlTransfer(
                0x21,
                0x09,
                0x0300 or reportId,
                intf.id,
                wirePayload,
                wirePayload.size,
                1000,
            )
        }
        if (usbDebug) logSlot[0] = HidBrokerProtocol.formatHexDump("HID FEAT OUT", payload)
        if (rc == -19) return HidBrokerProtocol.encodeRpcResponse(-19)
        if (rc >= 0) lastUsbActivityMs = SystemClock.elapsedRealtime()
        return HidBrokerProtocol.encodeRpcResponse(if (rc >= 0) rc else -5)
    }

    private fun handleGetFeature(
        clientFd: Int,
        requestedLen: Int,
        usbDebug: Boolean,
        logSlot: Array<String?>,
    ): ByteArray {
        val idBuf = ByteArray(1)
        if (NativePty.readExact(clientFd, idBuf, 0, 1, 2000) != 1) {
            return HidBrokerProtocol.encodeRpcResponse(-5)
        }
        val reportId = if (rdescMeta.usesReportIds) (idBuf[0].toInt() and 0xFF) else 0
        val len = requestedLen.coerceIn(1, 4096)
        val buf = ByteArray(len).apply { this[0] = reportId.toByte() }
        val rc = synchronized(usbIoLock) {
            if (loopbackMode && connection == null) return@synchronized -2
            val conn = connection ?: return@synchronized -19
            val intf = hidInterface ?: return@synchronized -19
            lastUsbActivityMs = SystemClock.elapsedRealtime()
            conn.controlTransfer(0xA1, 0x01, 0x0300 or reportId, intf.id, buf, len, 1000)
        }
        if (rc == -2) return HidBrokerProtocol.encodeRpcResponse(len, ByteArray(len))
        if (rc == -19) return HidBrokerProtocol.encodeRpcResponse(-19)
        return if (rc >= 0) {
            lastUsbActivityMs = SystemClock.elapsedRealtime()
            val out = buf.copyOf(rc)
            if (usbDebug) logSlot[0] = HidBrokerProtocol.formatHexDump("HID FEAT IN", out)
            HidBrokerProtocol.encodeRpcResponse(rc, out)
        } else {
            HidBrokerProtocol.encodeRpcResponse(-5)
        }
    }

    private fun closeClient(fd: Int) {
        synchronized(clientFdLock) {
            dataClientFds.remove(fd)
            if (allClientFds.remove(fd)) {
                NativePty.closeFd(fd)
            }
        }
    }

    fun stop() = synchronized(lifecycleLock) {
        running.set(false)
        loopbackMode = false
        val aThread = acceptThread
        acceptThread = null
        val prevServerFd = serverFd
        serverFd = -1
        if (prevServerFd >= 0) {
            NativePty.shutdownFd(prevServerFd)
        }
        joinThreadQuietly(aThread, 2_200L)
        if (prevServerFd >= 0) {
            NativePty.closeFd(prevServerFd)
        }
        // Wake all clients via non-blocking shutdown(SHUT_RDWR) under clientFdLock so closeClient()
        // cannot close+reuse an FD concurrently with shutdownFd().
        synchronized(clientFdLock) {
            allClientFds.forEach { NativePty.shutdownFd(it) }
        }
        val threadsToJoin = clientThreads.toList()
        threadsToJoin.forEach { joinThreadQuietly(it, 2_200L) }
        clientThreads.clear()
        // Join readerThread + keepaliveThread before closing remaining dataClientFds.
        releaseUsbConnectionOnly()
        val fdsToClose = synchronized(clientFdLock) {
            val copy = allClientFds.toList()
            dataClientFds.clear()
            allClientFds.clear()
            copy
        }
        fdsToClose.forEach { NativePty.closeFd(it) }
        socketPath?.let { runCatching { File(it).delete() } }
        socketPath = null
    }

    companion object {
        // Fallback 64-byte vendor HID report descriptor (Usage Page 0xFF00, 64B IN + 64B OUT).
        val DEFAULT_HEX_V2_RDESC = byteArrayOf(
            0x06, 0x00, 0xFF.toByte(),       // Usage Page (Vendor Defined 0xFF00)
            0x09, 0x01,                      // Usage (0x01)
            0xA1.toByte(), 0x01,             // Collection (Application)
            0x15, 0x00,                      //   Logical Minimum (0)
            0x26, 0xFF.toByte(), 0x00,       //   Logical Maximum (255)
            0x75, 0x08,                      //   Report Size (8)
            0x95.toByte(), 0x40,             //   Report Count (64)
            0x09, 0x01,                      //   Usage (0x01)
            0x81.toByte(), 0x02,             //   Input (Data,Var,Abs)
            0x95.toByte(), 0x40,             //   Report Count (64)
            0x09, 0x01,                      //   Usage (0x01)
            0x91.toByte(), 0x02,             //   Output (Data,Var,Abs)
            0xC0.toByte(),                   // End Collection
        )

        fun findHidInterface(device: UsbDevice): UsbInterface? {
            fun hasInterruptIn(intf: UsbInterface): Boolean {
                for (i in 0 until intf.endpointCount) {
                    val ep = intf.getEndpoint(i)
                    if (ep.direction == UsbConstants.USB_DIR_IN && ep.type == UsbConstants.USB_ENDPOINT_XFER_INT) {
                        return true
                    }
                }
                return false
            }

            val interfaces = (0 until device.interfaceCount).map { device.getInterface(it) }
            return interfaces.firstOrNull {
                it.interfaceClass == UsbConstants.USB_CLASS_HID && it.interfaceProtocol == 0 && hasInterruptIn(it)
            } ?: interfaces.firstOrNull {
                it.interfaceClass == UsbConstants.USB_CLASS_HID && hasInterruptIn(it)
            } ?: interfaces.firstOrNull {
                it.interfaceClass == UsbConstants.USB_CLASS_HID
            }
        }
    }
}
