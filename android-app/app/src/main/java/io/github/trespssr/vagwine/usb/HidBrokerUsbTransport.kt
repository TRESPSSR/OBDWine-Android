package io.github.trespssr.vagwine.usb

import android.content.Context
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import io.github.trespssr.vagwine.model.DiagnosticPreset
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class HidBrokerUsbTransport {
    private val running = AtomicBoolean(false)
    private val readerGen = AtomicInteger(0)
    private var currentDevice: UsbDevice? = null
    private var connection: UsbDeviceConnection? = null
    private var hidInterface: UsbInterface? = null
    private var epIn: UsbEndpoint? = null
    private var epOut: UsbEndpoint? = null
    private var serverFd: Int = -1
    private var socketPath: String? = null
    private val dataClientFds = CopyOnWriteArrayList<Int>()
    private val allClientFds = CopyOnWriteArrayList<Int>()

    private var vendorId: Int = 0x0483
    private var productId: Int = 0xA0CB
    private var productName: String = "Ross-Tech HEX-V2"
    private var reportDescriptor: ByteArray = DEFAULT_HEX_V2_RDESC

    val activeSocketPath: String?
        get() = if (running.get()) socketPath else null

    fun currentDeviceId(): Int? = currentDevice?.deviceId

    fun start(
        context: Context,
        device: UsbDevice,
        sockPath: String,
        diagnosticPreset: DiagnosticPreset,
        onLog: (String) -> Unit,
    ): Boolean {
        if (running.get()) return true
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

        vendorId = device.vendorId
        productId = device.productId
        productName = device.productName?.takeIf { it.isNotBlank() } ?: "USB HID Interface"

        var inEp: UsbEndpoint? = null
        var outEp: UsbEndpoint? = null
        for (i in 0 until intf.endpointCount) {
            val ep = intf.getEndpoint(i)
            if (ep.direction == UsbConstants.USB_DIR_IN && ep.type == UsbConstants.USB_ENDPOINT_XFER_INT) {
                inEp = ep
            } else if (ep.direction == UsbConstants.USB_DIR_OUT && ep.type == UsbConstants.USB_ENDPOINT_XFER_INT) {
                outEp = ep
            }
        }

        val rdescBuf = ByteArray(4096)
        val rdescLen = conn.controlTransfer(
            0x81, // USB_DIR_IN | USB_TYPE_STANDARD | USB_RECIP_INTERFACE
            0x06, // USB_REQ_GET_DESCRIPTOR
            0x2200, // HID Report Descriptor (0x22 << 8 | 0)
            intf.id,
            rdescBuf,
            rdescBuf.size,
            2000,
        )
        reportDescriptor = if (rdescLen > 0) rdescBuf.copyOf(rdescLen) else DEFAULT_HEX_V2_RDESC

        currentDevice = device
        connection = conn
        hidInterface = intf
        epIn = inEp
        epOut = outEp

        if (!bindAndLaunchServer(sockPath, diagnosticPreset, onLog)) {
            stop()
            return false
        }

        startReaderLoop(conn, inEp, diagnosticPreset == DiagnosticPreset.USB_HID_SERIAL, onLog)

        onLog(
            "HID socket bridge active: %04x:%04x rdesc=%dB sock=%s".format(
                vendorId,
                productId,
                reportDescriptor.size,
                sockPath,
            ),
        )
        return true
    }

    @Synchronized
    fun reattachDevice(
        context: Context,
        device: UsbDevice,
        diagnosticPreset: DiagnosticPreset,
        onLog: (String) -> Unit,
    ): Boolean {
        if (!running.get()) return false
        val manager = context.getSystemService(UsbManager::class.java) ?: return false
        if (!manager.hasPermission(device)) return false
        val intf = findHidInterface(device) ?: return false
        val conn = manager.openDevice(device) ?: return false
        if (!conn.claimInterface(intf, true)) {
            runCatching { conn.close() }
            return false
        }

        var inEp: UsbEndpoint? = null
        var outEp: UsbEndpoint? = null
        for (i in 0 until intf.endpointCount) {
            val ep = intf.getEndpoint(i)
            if (ep.direction == UsbConstants.USB_DIR_IN && ep.type == UsbConstants.USB_ENDPOINT_XFER_INT) {
                inEp = ep
            } else if (ep.direction == UsbConstants.USB_DIR_OUT && ep.type == UsbConstants.USB_ENDPOINT_XFER_INT) {
                outEp = ep
            }
        }
        val rdescBuf = ByteArray(4096)
        val rdescLen = conn.controlTransfer(0x81, 0x06, 0x2200, intf.id, rdescBuf, rdescBuf.size, 2000)

        readerGen.incrementAndGet()
        hidInterface?.let { prevIntf -> runCatching { connection?.releaseInterface(prevIntf) } }
        runCatching { connection?.close() }

        currentDevice = device
        connection = conn
        hidInterface = intf
        epIn = inEp
        epOut = outEp
        vendorId = device.vendorId
        productId = device.productId
        productName = device.productName?.takeIf { it.isNotBlank() } ?: productName
        if (rdescLen > 0) reportDescriptor = rdescBuf.copyOf(rdescLen)

        startReaderLoop(conn, inEp, diagnosticPreset == DiagnosticPreset.USB_HID_SERIAL, onLog)
        onLog("HID socket bridge reattached: %04x:%04x rdesc=%dB".format(vendorId, productId, reportDescriptor.size))
        return true
    }

    private fun startReaderLoop(
        conn: UsbDeviceConnection,
        inEp: UsbEndpoint?,
        usbDebug: Boolean,
        onLog: (String) -> Unit,
    ) {
        if (inEp == null) return
        val gen = readerGen.incrementAndGet()
        Thread({
            val pktBuf = ByteArray(inEp.maxPacketSize.coerceAtLeast(64))
            while (running.get() && readerGen.get() == gen) {
                val n = conn.bulkTransfer(inEp, pktBuf, pktBuf.size, 250)
                if (n > 0) {
                    val payload = pktBuf.copyOf(n)
                    if (usbDebug) {
                        onLog(HidBrokerProtocol.formatHexDump("HID IN", payload))
                    }
                    val frame = HidBrokerProtocol.encodeDataFrame(payload)
                    for (clientFd in dataClientFds) {
                        val written = NativePty.writeAll(clientFd, frame, 0, frame.size)
                        if (written < 0) {
                            dataClientFds.remove(clientFd)
                        }
                    }
                }
            }
        }, "vagwine-hid-in-$gen").apply { isDaemon = true; start() }
    }

    fun startLoopbackTestServer(
        sockPath: String,
        vid: Int = 0x0483,
        pid: Int = 0xA0CB,
        name: String = "USB HID Test Loopback",
        onLog: (String) -> Unit,
    ): Boolean {
        if (running.get()) return true
        vendorId = vid
        productId = pid
        productName = name
        reportDescriptor = DEFAULT_HEX_V2_RDESC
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

        Thread({
            while (running.get()) {
                val clientFd = NativePty.acceptUnixClient(fd, 250)
                if (clientFd >= 0) {
                    allClientFds += clientFd
                    handleClientAsync(clientFd, usbDebug, onLog)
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
        Thread({
            val roleBuf = ByteArray(1)
            val r = NativePty.readExact(clientFd, roleBuf, 0, 1, 2000)
            if (r != 1) {
                closeClient(clientFd)
                return@Thread
            }
            val ack = byteArrayOf(HidBrokerProtocol.ROLE_ACK)
            if (NativePty.writeAll(clientFd, ack, 0, 1) != 1) {
                closeClient(clientFd)
                return@Thread
            }

            if (roleBuf[0] == HidBrokerProtocol.ROLE_DATA) {
                dataClientFds += clientFd
                return@Thread
            }

            if (roleBuf[0] != HidBrokerProtocol.ROLE_CONTROL) {
                closeClient(clientFd)
                return@Thread
            }

            val hdr = ByteArray(5)
            while (running.get()) {
                val hn = NativePty.readExact(clientFd, hdr, 0, 5, 5000)
                if (hn == -110) continue // ETIMEDOUT
                if (hn <= 0) break

                val (op, arg) = HidBrokerProtocol.decodeRpcRequestHeader(hdr)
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
                    HidBrokerProtocol.OP_WRITE_OUT -> handleWriteOut(clientFd, arg, usbDebug, onLog)
                    HidBrokerProtocol.OP_SET_FEATURE -> handleSetFeature(clientFd, arg, usbDebug, onLog)
                    HidBrokerProtocol.OP_GET_FEATURE -> handleGetFeature(clientFd, arg, usbDebug, onLog)
                    else -> HidBrokerProtocol.encodeRpcResponse(-22) // EINVAL
                }
                if (NativePty.writeAll(clientFd, response, 0, response.size) != response.size) {
                    break
                }
            }
            closeClient(clientFd)
        }, "vagwine-hid-ctrl-$clientFd").apply { isDaemon = true; start() }
    }

    private fun handleWriteOut(
        clientFd: Int,
        length: Int,
        usbDebug: Boolean,
        onLog: (String) -> Unit,
    ): ByteArray {
        val len = length.coerceIn(0, 4096)
        val payload = ByteArray(len)
        if (len > 0 && NativePty.readExact(clientFd, payload, 0, len, 2000) != len) {
            return HidBrokerProtocol.encodeRpcResponse(-5) // EIO
        }
        if (usbDebug) onLog(HidBrokerProtocol.formatHexDump("HID OUT", payload))
        val conn = connection ?: return HidBrokerProtocol.encodeRpcResponse(len)
        val intf = hidInterface ?: return HidBrokerProtocol.encodeRpcResponse(-19)
        val outEndpoint = epOut
        val sent = if (outEndpoint != null) {
            conn.bulkTransfer(outEndpoint, payload, payload.size, 1000)
        } else {
            val reportId = if (payload.isNotEmpty()) payload[0].toInt() and 0xFF else 0
            conn.controlTransfer(0x21, 0x09, 0x0200 or reportId, intf.id, payload, payload.size, 1000)
        }
        return if (sent >= 0) {
            HidBrokerProtocol.encodeRpcResponse(sent)
        } else {
            HidBrokerProtocol.encodeRpcResponse(-5)
        }
    }

    private fun handleSetFeature(
        clientFd: Int,
        length: Int,
        usbDebug: Boolean,
        onLog: (String) -> Unit,
    ): ByteArray {
        val len = length.coerceIn(0, 4096)
        val payload = ByteArray(len)
        if (len > 0 && NativePty.readExact(clientFd, payload, 0, len, 2000) != len) {
            return HidBrokerProtocol.encodeRpcResponse(-5)
        }
        if (usbDebug) onLog(HidBrokerProtocol.formatHexDump("HID FEAT OUT", payload))
        val conn = connection ?: return HidBrokerProtocol.encodeRpcResponse(len)
        val intf = hidInterface ?: return HidBrokerProtocol.encodeRpcResponse(-19)
        val reportId = if (payload.isNotEmpty()) payload[0].toInt() and 0xFF else 0
        val rc = conn.controlTransfer(0x21, 0x09, 0x0300 or reportId, intf.id, payload, payload.size, 1000)
        return HidBrokerProtocol.encodeRpcResponse(if (rc >= 0) rc else -5)
    }

    private fun handleGetFeature(
        clientFd: Int,
        requestedLen: Int,
        usbDebug: Boolean,
        onLog: (String) -> Unit,
    ): ByteArray {
        val idBuf = ByteArray(1)
        if (NativePty.readExact(clientFd, idBuf, 0, 1, 2000) != 1) {
            return HidBrokerProtocol.encodeRpcResponse(-5)
        }
        val reportId = idBuf[0].toInt() and 0xFF
        val len = requestedLen.coerceIn(1, 4096)
        val conn = connection ?: return HidBrokerProtocol.encodeRpcResponse(len, ByteArray(len))
        val intf = hidInterface ?: return HidBrokerProtocol.encodeRpcResponse(-19)
        val buf = ByteArray(len).apply { this[0] = reportId.toByte() }
        val rc = conn.controlTransfer(0xA1, 0x01, 0x0300 or reportId, intf.id, buf, len, 1000)
        return if (rc >= 0) {
            val out = buf.copyOf(rc)
            if (usbDebug) onLog(HidBrokerProtocol.formatHexDump("HID FEAT IN", out))
            HidBrokerProtocol.encodeRpcResponse(rc, out)
        } else {
            HidBrokerProtocol.encodeRpcResponse(-5)
        }
    }

    private fun closeClient(fd: Int) {
        dataClientFds.remove(fd)
        allClientFds.remove(fd)
        NativePty.closeFd(fd)
    }

    fun stop() {
        running.set(false)
        readerGen.incrementAndGet()
        allClientFds.forEach { NativePty.closeFd(it) }
        allClientFds.clear()
        dataClientFds.clear()
        if (serverFd >= 0) {
            NativePty.closeFd(serverFd)
            serverFd = -1
        }
        socketPath?.let { runCatching { File(it).delete() } }
        socketPath = null
        hidInterface?.let { intf -> runCatching { connection?.releaseInterface(intf) } }
        runCatching { connection?.close() }
        currentDevice = null
        hidInterface = null
        epIn = null
        epOut = null
        connection = null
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
            for (i in 0 until device.interfaceCount) {
                val intf = device.getInterface(i)
                if (intf.interfaceClass == UsbConstants.USB_CLASS_HID) return intf
            }
            return if (device.interfaceCount > 0) device.getInterface(0) else null
        }
    }
}
