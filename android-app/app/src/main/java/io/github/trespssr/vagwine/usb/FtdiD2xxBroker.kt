package io.github.trespssr.vagwine.usb

import android.content.Context
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Process
import android.os.SystemClock
import io.github.trespssr.vagwine.model.DiagnosticPreset
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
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
    private val txSequenceLock = Any()
    private val usbIoLock = Any()
    private val running = AtomicBoolean(false)
    private val readerGen = AtomicInteger(0)
    private val keepaliveGen = AtomicInteger(0)
    private val purgeGen = AtomicInteger(0)
    private val rxPurgeGateDepth = AtomicInteger(0)
    private val txSeq = AtomicLong(0L)
    @Volatile
    private var purgeInFlight: Boolean = false
    @Volatile
    private var purgeCompletedNs: Long = System.nanoTime() - 10_000_000_000L
    @Volatile
    private var lastUsbActivityMs: Long = SystemClock.elapsedRealtime()
    @Volatile
    private var lastRxObservedNs: Long = 0L
    @Volatile
    private var loggedIdleTimeoutSinceRx: Boolean = true
    private val activeClients = CopyOnWriteArrayList<Socket>()
    private val activeClientThreads: MutableSet<Thread> =
        Collections.newSetFromMap(ConcurrentHashMap<Thread, Boolean>())
    @Volatile
    private var serverSocket: ServerSocket? = null
    @Volatile
    private var acceptThread: Thread? = null
    @Volatile
    private var readerThread: Thread? = null
    @Volatile
    private var keepaliveThread: Thread? = null
    @Volatile
    private var timerThread: Thread? = null
    @Volatile
    private var klineCoalescer: KlineFastInitCoalescer? = null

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
    private var manufacturerStr: String = ""
    @Volatile
    private var locId: Int = 1

    private val openHandle = AtomicInteger(0)
    private val activeHandleId = AtomicInteger(1)
    private val ring = FtdiRingBuffer()

    @Volatile
    private var lastModemStatus: Int = 0x6000
    @Volatile
    private var lastModemStatusNs: Long = 0L
    @Volatile
    private var lastDataWordValue: Int = 8 // 8N1
    @Volatile
    private var currentBaudRate: Int = 9600
    @Volatile
    private var lastDtr: Boolean? = null
    @Volatile
    private var lastRts: Boolean? = null
    @Volatile
    private var currentLatencyMs: Int = 16
    @Volatile
    private var currentBitMode: Int = 0
    @Volatile
    private var writeTimeoutMs: Int = 2000
    @Volatile
    private var usbDebug: Boolean = false
    @Volatile
    private var onUnexpectedDisconnect: ((String) -> Unit)? = null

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
        onUnexpectedDisconnect: ((String) -> Unit)? = null,
        onLog: (String) -> Unit,
    ): Int? = synchronized(lifecycleLock) {
        if (running.get()) return serverSocket?.localPort
        this.onUnexpectedDisconnect = onUnexpectedDisconnect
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
        manufacturerStr = runCatching { usbDevice.manufacturerName }.getOrNull()?.takeIf { it.isNotBlank() }
            ?: UsbDescriptorHelper.readUsbStringDescriptor(conn, raw, 14)
            ?: ""
        serialStr = runCatching { usbDevice.serialNumber }.getOrNull()?.takeIf { it.isNotBlank() }
            ?: UsbDescriptorHelper.readUsbStringDescriptor(conn, raw, 16)
            ?: "RT000001"
        descStr = runCatching { usbDevice.productName }.getOrNull()?.takeIf { it.isNotBlank() }
            ?: UsbDescriptorHelper.readUsbStringDescriptor(conn, raw, 15)
            ?: "USB Serial Interface"
        locId = usbDevice.deviceId.takeIf { it > 0 } ?: 1
        ftdiChannelIndex = intf.id + 1
        usbDebug = diagnosticPreset == DiagnosticPreset.USB_HID_SERIAL
        currentBaudRate = 9600
        lastDataWordValue = 8
        lastDtr = null
        lastRts = null
        lastModemStatusNs = 0L
        rxPurgeGateDepth.set(0)
        lastUsbActivityMs = SystemClock.elapsedRealtime()
        val defaultLat = FtdiD2xxProtocol.clampLatencyMs(1, chipType)
        val latRc = synchronized(usbIoLock) {
            vendorOut(conn, SIO_SET_LATENCY_TIMER, defaultLat, ftdiChannelIndex)
        }
        if (latRc >= 0) {
            currentLatencyMs = defaultLat
        } else {
            onLog("FTDI D2XX initial SET_LATENCY($defaultLat ms) rc=$latRc")
        }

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
        val coalescer = KlineFastInitCoalescer(
            ops = buildCoalescerOps(),
            clock = NativeMonotonicClock,
            txSequenceLock = txSequenceLock,
            usbDebug = usbDebug,
            isStillActive = { running.get() && connection != null },
            onLog = onLog,
            onUnexpectedDisconnect = { reason -> onUnexpectedDisconnect?.invoke(reason) },
        )
        klineCoalescer = coalescer
        timerThread = coalescer.startTimerThread("vagwine-d2xx-kline-timer-$gen") {
            boostBridgeThreadPriority()
        }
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

    fun onDeviceDetached(onLog: (String) -> Unit) = synchronized(lifecycleLock) {
        if (!running.get() || connection == null) return
        val prevCoalescer = klineCoalescer
        klineCoalescer = null
        prevCoalescer?.close()
        rxPurgeGateDepth.set(0)
        val prevReader = readerThread
        val prevKeepalive = keepaliveThread
        val prevTimer = timerThread
        readerThread = null
        keepaliveThread = null
        timerThread = null
        openHandle.set(0)
        lastDtr = null
        lastRts = null
        lastModemStatusNs = 0L
        readerGen.incrementAndGet()
        keepaliveGen.incrementAndGet()
        purgeGen.incrementAndGet()
        ring.wakeAll()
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
        joinThreadQuietly(prevReader)
        joinThreadQuietly(prevKeepalive)
        joinThreadQuietly(prevTimer)
        purgeGen.incrementAndGet()
        ring.purge()
        ring.wakeAll()
        onLog("FTDI D2XX device detached; locked out for this session (restart required)")
    }

    private fun joinThreadQuietly(t: Thread?) {
        if (t != null && t !== Thread.currentThread() && t.isAlive) {
            runCatching { t.interrupt() }
            runCatching { t.join(1_000L) }
        }
    }

    fun stop() = synchronized(lifecycleLock) {
        running.set(false)
        val prevCoalescer = klineCoalescer
        klineCoalescer = null
        prevCoalescer?.close()
        rxPurgeGateDepth.set(0)
        readerGen.incrementAndGet()
        keepaliveGen.incrementAndGet()
        purgeGen.incrementAndGet()
        val prevReader = readerThread
        val prevKeepalive = keepaliveThread
        val prevAccept = acceptThread
        val prevTimer = timerThread
        readerThread = null
        keepaliveThread = null
        acceptThread = null
        timerThread = null
        openHandle.set(0)
        lastDtr = null
        lastRts = null
        lastModemStatusNs = 0L
        ring.purge()
        ring.wakeAll()
        activeClients.forEach { runCatching { it.close() } }
        activeClients.clear()
        runCatching { serverSocket?.close() }
        serverSocket = null
        joinThreadQuietly(prevAccept)
        val clientThreadsSnapshot = activeClientThreads.toList()
        val joinDeadlineNs = System.nanoTime() + 1_000_000_000L
        for (t in clientThreadsSnapshot) {
            if (t === Thread.currentThread() || !t.isAlive) continue
            val remMs = ((joinDeadlineNs - System.nanoTime()) + 999_999L) / 1_000_000L
            if (remMs <= 0L) break
            runCatching { t.interrupt() }
            runCatching { t.join(minOf(250L, remMs)) }
        }
        activeClientThreads.clear()
        joinThreadQuietly(prevReader)
        joinThreadQuietly(prevKeepalive)
        joinThreadQuietly(prevTimer)
        synchronized(usbIoLock) {
            runCatching {
                val c = connection
                val intf = usbInterface
                if (c != null && (lastDataWordValue and 0x4000) != 0) {
                    val cleared = lastDataWordValue and 0x4000.inv()
                    lastDataWordValue = cleared
                    vendorOut(c, SIO_SET_DATA, cleared, ftdiChannelIndex)
                }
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

    private fun boostBridgeThreadPriority() {
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
        runCatching { NativePty.setTimerSlackNs(1L) }
    }

    private fun buildCoalescerOps(): CoalescerHardwareOps = object : CoalescerHardwareOps {
        override fun isAttached(): Boolean = running.get() && connection != null

        override fun onActivity() {
            lastUsbActivityMs = SystemClock.elapsedRealtime()
        }

        override fun setBreak(enabled: Boolean) {
            synchronized(usbIoLock) {
                val rc = setBreakLocked(enabled)
                if (rc < 0) {
                    throw IOException("D2XX SIO_SET_DATA break=$enabled failed rc=$rc")
                }
            }
        }

        override fun beginRxPurgeGate() {
            rxPurgeGateDepth.incrementAndGet()
            purgeGen.incrementAndGet()
        }

        override fun completeRxPurge() {
            synchronized(usbIoLock) {
                val curConn = connection ?: throw IllegalStateException("USB serial device detached")
                val rc = performRxPurgeLocked(curConn, FtdiD2xxProtocol.SIO_PURGE_HOST_RX)
                if (rc < 0) {
                    throw IOException("D2XX SIO_RESET RX purge failed rc=$rc")
                }
            }
        }

        override fun endRxPurgeGate() {
            while (true) {
                val cur = rxPurgeGateDepth.get()
                if (cur <= 0 || rxPurgeGateDepth.compareAndSet(cur, cur - 1)) break
            }
            purgeGen.incrementAndGet()
        }

        override fun flushPtyOnly(flushTx: Boolean, flushRx: Boolean) {
            if (flushRx) {
                purgeGen.incrementAndGet()
                ring.purge()
            }
        }

        override fun writeFrame(packet: ByteArray): WriteAttemptResult = synchronized(usbIoLock) {
            val sent = bulkWriteLocked(packet)
            when {
                sent < 0 -> WriteAttemptResult(
                    WriteOutcome.ABORTED,
                    if (sent == -1) "D2XX write aborted: device detached" else "D2XX write aborted: bulk OUT missing",
                )
                sent == packet.size -> WriteAttemptResult(WriteOutcome.OK, sentPacket = packet)
                else -> WriteAttemptResult(WriteOutcome.ABORTED, "D2XX write short/error sent=$sent/${packet.size}")
            }
        }
    }

    private fun acceptLoop(srv: ServerSocket, onLog: (String) -> Unit) {
        while (running.get()) {
            val client = try {
                srv.accept().apply { tcpNoDelay = true }
            } catch (_: Throwable) {
                break
            }
            if (!running.get()) {
                runCatching { client.close() }
                break
            }
            activeClients += client
            val clientThread = Thread({ handleClient(client, onLog) }, "vagwine-ftdi-rpc").apply {
                isDaemon = true
            }
            activeClientThreads.add(clientThread)
            try {
                clientThread.start()
            } catch (t: Throwable) {
                activeClientThreads.remove(clientThread)
                activeClients.remove(client)
                runCatching { client.close() }
                throw t
            }
        }
    }

    private fun bulkInLoop(gen: Int, conn: UsbDeviceConnection, inEp: UsbEndpoint, onLog: (String) -> Unit) {
        boostBridgeThreadPriority()
        val maxPkt = inEp.maxPacketSize.coerceAtLeast(64)
        val raw = ByteArray(maxPkt * 8)
        val strippedBuf = ByteArray(raw.size)
        var fastErrCount = 0
        var consecutiveHaltRecoveries = 0
        while (running.get() && readerGen.get() == gen) {
            if (!ring.waitForSpace(raw.size, 50L, running, readerGen, gen)) {
                continue
            }
            val pg = purgeGen.get()
            val txBefore = txSeq.get()
            val bulkTimeoutMs = (currentLatencyMs + 35).coerceIn(50, 300)
            val t0 = SystemClock.elapsedRealtime()
            val n = conn.bulkTransfer(inEp, raw, raw.size, bulkTimeoutMs)
            val completedNs = System.nanoTime()
            if (!running.get() || readerGen.get() != gen) break
            if (n > 0) {
                fastErrCount = 0
                consecutiveHaltRecoveries = 0
                lastUsbActivityMs = SystemClock.elapsedRealtime()
                val appendPurgeGen = ring.purgeGeneration()
                val curPg = purgeGen.get()
                if (
                    FtdiD2xxProtocol.shouldDropAfterPurge(
                        startPurgeGen = pg,
                        currentPurgeGen = curPg,
                        purgeInFlight = purgeInFlight || rxPurgeGateDepth.get() > 0,
                        completedNs = completedNs,
                        purgeCompletedNs = purgeCompletedNs,
                        txSeqBefore = txBefore,
                        txSeqCurrent = txSeq.get(),
                    )
                ) {
                    continue
                }
                if (n == 2) {
                    val modemPair = (raw[0].toInt() and 0xFF) or ((raw[1].toInt() and 0xFF) shl 8)
                    val prevModem = lastModemStatus
                    lastModemStatus = modemPair
                    lastModemStatusNs = completedNs
                    if ((modemPair and 0xFF) != (prevModem and 0xFF)) {
                        ring.recordEvent(FtdiD2xxProtocol.FT_EVENT_MODEM_STATUS)
                    }
                } else if (n > 2) {
                    val packed = FtdiD2xxProtocol.stripBulkInPacketsInto(raw, n, maxPkt, strippedBuf)
                    val modemPair = (packed ushr 32).toInt()
                    val outLen = packed.toInt()
                    val prevModem = lastModemStatus
                    lastModemStatus = modemPair
                    lastModemStatusNs = completedNs
                    val modemChanged = (modemPair and 0xFF) != (prevModem and 0xFF)
                    if (outLen > 0) {
                        val dropped = ring.appendIfPurgeGenMatches(
                            strippedBuf,
                            0,
                            outLen,
                            appendPurgeGen,
                            recordRxCharEvent = true,
                        )
                        if (dropped >= 0) {
                            lastRxObservedNs = completedNs
                            loggedIdleTimeoutSinceRx = false
                            klineCoalescer?.onRxObserved()
                            if (dropped > 0) {
                                onLog("[usb] WARNING: FTDI RX buffer overrun dropped $dropped byte(s)")
                            }
                            if (usbDebug) {
                                onLog(HidBrokerProtocol.formatHexDump("D2XX IN", strippedBuf.copyOf(outLen)))
                            }
                        }
                    }
                    if (modemChanged) {
                        ring.recordEvent(FtdiD2xxProtocol.FT_EVENT_MODEM_STATUS)
                    }
                }
            } else if (n == 0) {
                fastErrCount = 0
            } else {
                if (!running.get() || readerGen.get() != gen) break
                val elapsed = SystemClock.elapsedRealtime() - t0
                if (elapsed < 5L) {
                    fastErrCount++
                    if (fastErrCount >= 20) {
                        val recovered = if (consecutiveHaltRecoveries < MAX_HALT_RECOVERIES) {
                            tryRecoverBulkInHalt(conn, inEp, onLog)
                        } else {
                            false
                        }
                        if (recovered) {
                            consecutiveHaltRecoveries++
                            fastErrCount = 0
                            try {
                                Thread.sleep(25L)
                            } catch (_: InterruptedException) {
                                break
                            }
                            continue
                        }
                        onLog("FTDI D2XX bulk IN failed repeatedly; disconnecting session cable")
                        onUnexpectedDisconnect?.invoke("FTDI D2XX bulk IN error")
                        break
                    }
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

    private fun tryRecoverBulkInHalt(
        conn: UsbDeviceConnection,
        inEp: UsbEndpoint,
        onLog: (String) -> Unit,
    ): Boolean = runCatching {
        val probeBuf = ByteArray(2)
        val epAddr = inEp.address and 0xFF
        val (probeRc, clearRc) = synchronized(usbIoLock) {
            if (connection !== conn) return@synchronized (-1 to -1)
            val pRc = conn.controlTransfer(
                FTDI_IN_REQTYPE,
                SIO_POLL_MODEM_STATUS,
                0,
                ftdiChannelIndex,
                probeBuf,
                2,
                200,
            )
            if (pRc < 2) return@synchronized (pRc to -1)
            lastUsbActivityMs = SystemClock.elapsedRealtime()
            lastModemStatus = (probeBuf[0].toInt() and 0xFF) or ((probeBuf[1].toInt() and 0xFF) shl 8)
            lastModemStatusNs = System.nanoTime()
            val cRc = conn.controlTransfer(
                USB_ENDPOINT_OUT_REQTYPE,
                USB_REQ_CLEAR_FEATURE,
                USB_FEATURE_ENDPOINT_HALT,
                epAddr,
                null,
                0,
                200,
            )
            pRc to cRc
        }
        if (probeRc >= 2) {
            onLog("FTDI D2XX bulk IN stalled while device alive; CLEAR_FEATURE(ENDPOINT_HALT ep=0x%02x) rc=%d".format(epAddr, clearRc))
            true
        } else {
            false
        }
    }.getOrDefault(false)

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
                        lastModemStatusNs = System.nanoTime()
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
        boostBridgeThreadPriority()
        try {
            sock.use { s ->
                val inp = DataInputStream(BufferedInputStream(s.getInputStream(), 8192))
                val out = s.getOutputStream()
                val hdr = ByteArray(16)
                val logSlot = arrayOfNulls<String>(2)
                val extraLogs = ArrayList<String>(4)
                var authenticated = sessionToken.isEmpty()
                while (running.get()) {
                    try {
                        inp.readFully(hdr)
                    } catch (_: EOFException) {
                        break
                    } catch (_: IOException) {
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
                    logSlot[0] = null
                    logSlot[1] = null
                    extraLogs.clear()
                    val resp = dispatch(cmd, flags, handle, payload, logSlot, extraLogs)
                    writeResponse(out, resp)
                    val log0 = logSlot[0]
                    if (log0 != null) {
                        logSlot[0] = null
                        onLog(log0)
                    }
                    val log1 = logSlot[1]
                    if (log1 != null) {
                        logSlot[1] = null
                        onLog(log1)
                    }
                    if (extraLogs.isNotEmpty()) {
                        for (msg in extraLogs) {
                            onLog(msg)
                        }
                        extraLogs.clear()
                    }
                }
            }
        } catch (_: IOException) {
            // Client disconnected or shut down mid-RPC (e.g. FT_Close shutdown()).
        } catch (e: Exception) {
            onLog("FTDI D2XX RPC client error: ${e.javaClass.simpleName}: ${e.message}")
        } finally {
            activeClients.remove(sock)
            activeClientThreads.remove(Thread.currentThread())
        }
    }

    private fun writeResponse(out: OutputStream, data: ByteArray) {
        out.write(data)
        out.flush()
    }

    private fun dispatch(
        cmd: Int,
        flags: Int,
        handle: Int,
        payload: ByteArray,
        logSlot: Array<String?>,
        extraLogs: MutableList<String>,
    ): ByteArray {
        val dev = device
        val conn = connection
        val coalescer = klineCoalescer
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
                        manufacturer = "",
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
                    manufacturer = manufacturerStr,
                ),
            )
        }

        if (dev == null || conn == null) {
            return FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_DEVICE_NOT_FOUND)
        }

        if (cmd == FtdiD2xxProtocol.CMD_OPEN) {
            val idx = if (payload.size >= 4) pb.int else 0
            if (idx != 0) return FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_DEVICE_NOT_FOUND)
            try {
                coalescer?.resetForSessionBoundary(extraLogs)
            } catch (_: IllegalStateException) {
                return FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_DEVICE_NOT_FOUND)
            } catch (e: IOException) {
                extraLogs += "D2XX OPEN coalescer boundary failed: ${e.message}"
            }
            val newHandle = synchronized(usbIoLock) {
                val curConn = connection ?: return@synchronized null
                val h = activeHandleId.incrementAndGet()
                openHandle.set(h)
                writeTimeoutMs = 2000
                lastDtr = null
                lastRts = null
                lastModemStatusNs = 0L
                performRxPurgeLocked(curConn, 0)
                val defaultLat = FtdiD2xxProtocol.clampLatencyMs(1, chipType)
                val latRc = vendorOut(curConn, SIO_SET_LATENCY_TIMER, defaultLat, ftdiChannelIndex)
                if (latRc >= 0) {
                    currentLatencyMs = defaultLat
                }
                h
            } ?: return FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_DEVICE_NOT_FOUND)
            if (usbDebug) logSlot[0] = "D2XX OPEN -> handle=$newHandle lat=${currentLatencyMs}ms"
            val out = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(newHandle).array()
            return FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_OK, out)
        }

        if (openHandle.get() == 0 || handle != openHandle.get()) {
            return FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_INVALID_HANDLE)
        }

        return try {
            when (cmd) {
                FtdiD2xxProtocol.CMD_CLOSE -> {
                    if (!openHandle.compareAndSet(handle, 0)) {
                        return FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_INVALID_HANDLE)
                    }
                    try {
                        coalescer?.resetForSessionBoundary(extraLogs)
                    } catch (e: Exception) {
                        extraLogs += "D2XX CLOSE coalescer boundary failed: ${e.message}"
                    } finally {
                        purgeGen.incrementAndGet()
                        lastRxObservedNs = 0L
                        loggedIdleTimeoutSinceRx = true
                        lastDtr = null
                        lastRts = null
                        lastModemStatusNs = 0L
                        ring.purge()
                        ring.wakeAll()
                    }
                    if (usbDebug) logSlot[0] = "D2XX CLOSE"
                    FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_OK)
                }
                FtdiD2xxProtocol.CMD_RESET -> {
                    try {
                        coalescer?.resetForSessionBoundary(extraLogs)
                    } catch (_: IllegalStateException) {
                        return FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_DEVICE_NOT_FOUND)
                    } catch (e: IOException) {
                        extraLogs += "D2XX RESET coalescer boundary failed: ${e.message}"
                    }
                    val rc = synchronized(usbIoLock) {
                        val curConn = connection ?: return@synchronized null
                        lastDtr = null
                        lastRts = null
                        lastModemStatusNs = 0L
                        performRxPurgeLocked(curConn, 0)
                    } ?: return FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_DEVICE_NOT_FOUND)
                    if (usbDebug) logSlot[0] = "D2XX RESET flags=$flags rc=$rc"
                    FtdiD2xxProtocol.buildResponse(if (rc >= 0) FtdiD2xxProtocol.FT_OK else FtdiD2xxProtocol.FT_IO_ERROR)
                }
                FtdiD2xxProtocol.CMD_PURGE -> {
                    val mask = if (payload.size >= 4) pb.int else 3
                    val purgeRead = (mask and FtdiD2xxProtocol.FT_PURGE_RX) != 0
                    val purgeWrite = (mask and FtdiD2xxProtocol.FT_PURGE_TX) != 0
                    var purgeOk = true
                    var detached = false
                    val applyImmediatePurge: (Boolean, Boolean) -> Unit = { pw, pr ->
                        val res = synchronized(usbIoLock) {
                            val curConn = connection ?: return@synchronized null
                            var allOk = true
                            if (pr && performRxPurgeLocked(curConn, FtdiD2xxProtocol.SIO_PURGE_HOST_RX) < 0) {
                                allOk = false
                            }
                            if (pw && vendorOut(curConn, SIO_RESET, FtdiD2xxProtocol.SIO_PURGE_HOST_TX, ftdiChannelIndex) < 0) {
                                allOk = false
                            }
                            allOk
                        }
                        if (res == null) {
                            detached = true
                        } else if (!res) {
                            purgeOk = false
                        }
                    }
                    if (coalescer != null) {
                        coalescer.onPurge(
                            purgeWrite = purgeWrite,
                            purgeRead = purgeRead,
                            applyImmediatePurge = applyImmediatePurge,
                            logs = extraLogs,
                        )
                    } else {
                        applyImmediatePurge(purgeWrite, purgeRead)
                    }
                    if (detached) return FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_DEVICE_NOT_FOUND)
                    if (usbDebug) logSlot[0] = "D2XX PURGE mask=$mask"
                    FtdiD2xxProtocol.buildResponse(if (purgeOk) FtdiD2xxProtocol.FT_OK else FtdiD2xxProtocol.FT_IO_ERROR)
                }
                FtdiD2xxProtocol.CMD_SET_BAUD -> {
                    val baud = if (payload.size >= 4) pb.int else 9600
                    val (wVal, wIdxRaw) = FtdiD2xxProtocol.encodeBaudDivisor(baud)
                    val wIdx = FtdiD2xxProtocol.encodeBaudIndex(wIdxRaw, chipType, ftdiChannelIndex)
                    val isChange = currentBaudRate == 0 || baud != currentBaudRate
                    var rc: Int? = 0
                    val applyParams = {
                        rc = synchronized(usbIoLock) {
                            val curConn = connection ?: return@synchronized null
                            val r = vendorOut(curConn, SIO_SET_BAUDRATE, wVal, wIdx)
                            if (r >= 0) currentBaudRate = baud
                            r
                        }
                    }
                    if (isChange && coalescer != null) {
                        coalescer.onConfigChange(applyParams, logs = extraLogs)
                    } else if (isChange || coalescer == null || coalescer.isIdle()) {
                        applyParams()
                    }
                    val finalRc = rc ?: return FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_DEVICE_NOT_FOUND)
                    if (usbDebug) logSlot[0] = "D2XX SET_BAUD $baud (wVal=0x%04x wIdx=0x%04x) rc=$finalRc".format(wVal, wIdx)
                    FtdiD2xxProtocol.buildResponse(if (finalRc >= 0) FtdiD2xxProtocol.FT_OK else FtdiD2xxProtocol.FT_IO_ERROR)
                }
                FtdiD2xxProtocol.CMD_SET_DIVISOR -> {
                    val div = if (payload.size >= 2) (pb.short.toInt() and 0xFFFF) else 0
                    val wIdx = FtdiD2xxProtocol.encodeDivisorIndex(chipType, ftdiChannelIndex)
                    val decodedBaud = FtdiD2xxProtocol.decodeBaudFromDivisor(div)
                    val isChange = currentBaudRate == 0 || decodedBaud != currentBaudRate
                    var rc: Int? = 0
                    val applyParams = {
                        rc = synchronized(usbIoLock) {
                            val curConn = connection ?: return@synchronized null
                            val r = vendorOut(curConn, SIO_SET_BAUDRATE, div, wIdx)
                            if (r >= 0) currentBaudRate = decodedBaud
                            r
                        }
                    }
                    if (isChange && coalescer != null) {
                        coalescer.onConfigChange(applyParams, logs = extraLogs)
                    } else if (isChange || coalescer == null || coalescer.isIdle()) {
                        applyParams()
                    }
                    val finalRc = rc ?: return FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_DEVICE_NOT_FOUND)
                    if (usbDebug) logSlot[0] = "D2XX SET_DIVISOR $div (baud=$decodedBaud) rc=$finalRc"
                    FtdiD2xxProtocol.buildResponse(if (finalRc >= 0) FtdiD2xxProtocol.FT_OK else FtdiD2xxProtocol.FT_IO_ERROR)
                }
                FtdiD2xxProtocol.CMD_SET_DATA -> {
                    if (payload.size < 3) return FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_INVALID_PARAMETER)
                    val bits = payload[0].toInt() and 0xFF
                    val stopBits = payload[1].toInt() and 0xFF
                    val parity = payload[2].toInt() and 0xFF
                    val newWord = FtdiD2xxProtocol.encodeDataWord(bits, stopBits, parity)
                    val isChange = newWord != (lastDataWordValue and 0x4000.inv())
                    var rc: Int? = 0
                    val applyParams = {
                        rc = synchronized(usbIoLock) {
                            val curConn = connection ?: return@synchronized null
                            val wireWord = newWord or (lastDataWordValue and 0x4000)
                            val r = vendorOut(curConn, SIO_SET_DATA, wireWord, ftdiChannelIndex)
                            if (r >= 0) lastDataWordValue = wireWord
                            r
                        }
                    }
                    if (isChange && coalescer != null) {
                        coalescer.onConfigChange(applyParams, logs = extraLogs)
                    } else if (isChange || coalescer == null || coalescer.isIdle()) {
                        applyParams()
                    }
                    val finalRc = rc ?: return FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_DEVICE_NOT_FOUND)
                    if (usbDebug) logSlot[0] = "D2XX SET_DATA bits=$bits stop=$stopBits parity=$parity rc=$finalRc"
                    FtdiD2xxProtocol.buildResponse(if (finalRc >= 0) FtdiD2xxProtocol.FT_OK else FtdiD2xxProtocol.FT_IO_ERROR)
                }
                FtdiD2xxProtocol.CMD_SET_FLOW -> {
                    if (payload.size < 4) return FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_INVALID_PARAMETER)
                    val flow = pb.short.toInt() and 0xFFFF
                    val xon = pb.get().toInt() and 0xFF
                    val xoff = pb.get().toInt() and 0xFF
                    val wVal = if (flow == 0x0400) ((xoff shl 8) or xon) else 0
                    val flowIndex = FtdiD2xxProtocol.encodeFlowIndex(flow, chipType, ftdiChannelIndex)
                    val rc = synchronized(usbIoLock) {
                        val curConn = connection ?: return@synchronized null
                        vendorOut(curConn, SIO_SET_FLOW_CTRL, wVal, flowIndex)
                    } ?: return FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_DEVICE_NOT_FOUND)
                    if (usbDebug) logSlot[0] = "D2XX SET_FLOW 0x%04x rc=$rc".format(flow)
                    FtdiD2xxProtocol.buildResponse(if (rc >= 0) FtdiD2xxProtocol.FT_OK else FtdiD2xxProtocol.FT_IO_ERROR)
                }
                FtdiD2xxProtocol.CMD_SET_MODEM_CTRL -> {
                    if (payload.size < 2) return FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_INVALID_PARAMETER)
                    val op = payload[0].toInt() and 0xFF
                    val state = payload[1].toInt() and 0xFF
                    val enabled = state != 0
                    when (op) {
                        1, 2 -> {
                            val prev = if (op == 1) lastDtr else lastRts
                            if (prev == enabled) {
                                if (usbDebug) logSlot[0] = "D2XX MODEM op=$op state=$state (unchanged)"
                                FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_OK)
                            } else {
                                var modemRc: Int? = null
                                val applyModem = {
                                    modemRc = synchronized(usbIoLock) {
                                        val curConn = connection ?: return@synchronized null
                                        val wVal = if (op == 1) {
                                            if (enabled) 0x0101 else 0x0100
                                        } else {
                                            if (enabled) 0x0202 else 0x0200
                                        }
                                        val r = vendorOut(curConn, SIO_SET_MODEM_CTRL, wVal, ftdiChannelIndex)
                                        if (r >= 0) {
                                            if (op == 1) lastDtr = enabled else lastRts = enabled
                                            lastModemStatusNs = 0L
                                        }
                                        r
                                    }
                                }
                                if (coalescer != null) {
                                    coalescer.onModemChange(applyModem, logs = extraLogs)
                                } else {
                                    applyModem()
                                }
                                val finalRc = modemRc ?: return FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_DEVICE_NOT_FOUND)
                                if (usbDebug) logSlot[0] = "D2XX MODEM op=$op state=$state rc=$finalRc"
                                FtdiD2xxProtocol.buildResponse(if (finalRc >= 0) FtdiD2xxProtocol.FT_OK else FtdiD2xxProtocol.FT_IO_ERROR)
                            }
                        }
                        3 -> {
                            val handled = if (coalescer != null) {
                                synchronized(usbIoLock) {
                                    lastModemStatusNs = 0L
                                }
                                coalescer.onBreak(enabled = enabled, currentBaud = currentBaudRate, logs = extraLogs)
                            } else {
                                val rc = synchronized(usbIoLock) {
                                    lastModemStatusNs = 0L
                                    setBreakLocked(enabled)
                                }
                                if (rc < 0) {
                                    return FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_IO_ERROR)
                                }
                                false
                            }
                            if (usbDebug) logSlot[0] = "D2XX MODEM op=3 state=$state coalesced=$handled"
                            FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_OK)
                        }
                        else -> FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_IO_ERROR)
                    }
                }
            FtdiD2xxProtocol.CMD_SET_LATENCY -> {
                if (payload.isEmpty()) return FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_INVALID_PARAMETER)
                val requested = payload[0].toInt() and 0xFF
                if (requested == 0) return FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_INVALID_PARAMETER)
                val timer = FtdiD2xxProtocol.clampLatencyMs(requested, chipType)
                val rc = synchronized(usbIoLock) {
                    val curConn = connection ?: return@synchronized null
                    val r = vendorOut(curConn, SIO_SET_LATENCY_TIMER, timer, ftdiChannelIndex)
                    if (r >= 0) currentLatencyMs = timer
                    r
                } ?: return FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_DEVICE_NOT_FOUND)
                if (usbDebug) logSlot[0] = "D2XX SET_LATENCY $timer ms (req=$requested) rc=$rc"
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
            FtdiD2xxProtocol.CMD_SET_CHARS -> {
                if (payload.size < 4) return FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_INVALID_PARAMETER)
                val evCh = payload[0].toInt() and 0xFF
                val evEn = payload[1].toInt() and 0xFF
                val erCh = payload[2].toInt() and 0xFF
                val erEn = payload[3].toInt() and 0xFF
                val res = synchronized(usbIoLock) {
                    val curConn = connection ?: return@synchronized null
                    val rc1 = vendorOut(curConn, SIO_SET_EVENT_CHAR, evCh or (if (evEn != 0) 0x0100 else 0), ftdiChannelIndex)
                    val rc2 = vendorOut(curConn, SIO_SET_ERROR_CHAR, erCh or (if (erEn != 0) 0x0100 else 0), ftdiChannelIndex)
                    rc1 to rc2
                } ?: return FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_DEVICE_NOT_FOUND)
                if (usbDebug) logSlot[0] = "D2XX SET_CHARS ev=0x%02x(%d) err=0x%02x(%d) rc=%d/%d".format(evCh, evEn, erCh, erEn, res.first, res.second)
                FtdiD2xxProtocol.buildResponse(if (res.first >= 0 && res.second >= 0) FtdiD2xxProtocol.FT_OK else FtdiD2xxProtocol.FT_IO_ERROR)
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
            FtdiD2xxProtocol.CMD_GET_MODEM_STATUS -> {
                if (connection == null || openHandle.get() != handle) {
                    return FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_DEVICE_NOT_FOUND)
                }
                val nowNs = System.nanoTime()
                val ms = if (FtdiD2xxProtocol.isModemStatusCacheFresh(lastModemStatusNs, nowNs)) {
                    lastModemStatus
                } else {
                    synchronized(usbIoLock) {
                        if (openHandle.get() != handle) {
                            return FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_INVALID_HANDLE)
                        }
                        val curConn = connection ?: return FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_DEVICE_NOT_FOUND)
                        val buf = ByteArray(2)
                        val rc = curConn.controlTransfer(FTDI_IN_REQTYPE, SIO_POLL_MODEM_STATUS, 0, ftdiChannelIndex, buf, 2, 1000)
                        if (rc >= 2) {
                            val fresh = (buf[0].toInt() and 0xFF) or ((buf[1].toInt() and 0xFF) shl 8)
                            lastUsbActivityMs = SystemClock.elapsedRealtime()
                            lastModemStatus = fresh
                            lastModemStatusNs = System.nanoTime()
                            fresh
                        } else {
                            lastModemStatus
                        }
                    }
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
                val rt = pb.int
                val wt = pb.int
                writeTimeoutMs = if (wt <= 0) 2000 else wt.coerceIn(200, 30_000)
                if (usbDebug) logSlot[0] = "D2XX SET_TIMEOUTS read=${rt}ms write=${wt}ms (effWrite=${writeTimeoutMs}ms)"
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
                if (connection == null || openHandle.get() != handle) {
                    return FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_DEVICE_NOT_FOUND)
                }
                val isPump = (flags and FtdiD2xxProtocol.FLAG_RX_PUMP) != 0
                if (usbDebug) {
                    if (data.isNotEmpty()) {
                        logSlot[0] = HidBrokerProtocol.formatHexDump("D2XX READ", data)
                        if (!isPump && data.size < minBytes && timeoutMs > 0) {
                            logSlot[1] = "D2XX READ partial timeout (got=${data.size} min=$minBytes max=$maxFetchBytes to=${timeoutMs}ms)"
                        }
                    } else if (!isPump && timeoutMs > 0) {
                        val nowNs = System.nanoTime()
                        val lastRx = lastRxObservedNs
                        val recentRx = lastRx != 0L && (nowNs - lastRx) in 0L..500_000_000L
                        if (timeoutMs >= 50) {
                            if (recentRx) loggedIdleTimeoutSinceRx = true
                            logSlot[0] = "D2XX READ timeout (min=$minBytes max=$maxFetchBytes to=${timeoutMs}ms)"
                        } else if (recentRx && !loggedIdleTimeoutSinceRx) {
                            loggedIdleTimeoutSinceRx = true
                            val afterRxMs = (nowNs - lastRx) / 1_000_000L
                            logSlot[0] = "D2XX READ timeout (min=$minBytes max=$maxFetchBytes to=${timeoutMs}ms afterRx=${afterRxMs}ms)"
                        }
                    }
                }
                FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_OK, data)
            }
            FtdiD2xxProtocol.CMD_WRITE -> {
                val result = coalescer?.interceptWrite(payload) ?: synchronized(usbIoLock) {
                    val sent = bulkWriteLocked(payload)
                    if (sent == payload.size) {
                        WriteAttemptResult(WriteOutcome.OK, sentPacket = payload)
                    } else {
                        WriteAttemptResult(WriteOutcome.ABORTED, "D2XX write short/error sent=$sent/${payload.size}")
                    }
                }
                val status = if (result.outcome == WriteOutcome.OK) FtdiD2xxProtocol.FT_OK else FtdiD2xxProtocol.FT_IO_ERROR
                val sent = if (result.outcome == WriteOutcome.OK) payload.size else 0
                if (usbDebug && payload.isNotEmpty()) {
                    logSlot[0] = HidBrokerProtocol.formatHexDump("D2XX WRITE($sent)", payload)
                }
                val out = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(sent).array()
                FtdiD2xxProtocol.buildResponse(status, out)
            }
            FtdiD2xxProtocol.CMD_READ_EE -> {
                if (payload.size < 4) return FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_INVALID_PARAMETER)
                val wordOff = pb.int
                val word = readEepromWord(wordOff)
                    ?: return FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_IO_ERROR)
                if (usbDebug) logSlot[0] = "D2XX READ_EE[0x%02x]=0x%04x".format(wordOff, word)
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
        } catch (e: IllegalStateException) {
            extraLogs += "D2XX cmd=0x%02x aborted (detached): %s".format(cmd, e.message)
            FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_DEVICE_NOT_FOUND)
        } catch (e: IOException) {
            extraLogs += "D2XX cmd=0x%02x I/O error: %s".format(cmd, e.message)
            FtdiD2xxProtocol.buildResponse(FtdiD2xxProtocol.FT_IO_ERROR)
        }
    }

    private fun setBreakLocked(enabled: Boolean): Int {
        val curConn = connection ?: throw IllegalStateException("USB serial device detached")
        val breakVal = if (enabled) (lastDataWordValue or 0x4000) else (lastDataWordValue and 0x4000.inv())
        val rc = vendorOut(curConn, SIO_SET_DATA, breakVal, ftdiChannelIndex)
        if (rc >= 0) {
            lastDataWordValue = breakVal
        }
        return rc
    }

    private fun bulkWriteLocked(payload: ByteArray): Int {
        val curConn = connection ?: return -1
        val outEp = epOut ?: return -2
        txSeq.incrementAndGet()
        lastUsbActivityMs = SystemClock.elapsedRealtime()
        var sent = 0
        val deadlineNs = System.nanoTime() + writeTimeoutMs.toLong() * 1_000_000L
        while (sent < payload.size) {
            val remMs = ((deadlineNs - System.nanoTime()) + 999_999L) / 1_000_000L
            if (remMs <= 0L) break
            val chunkLen = minOf(payload.size - sent, 4096)
            val chunkTimeout = remMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            val n = curConn.bulkTransfer(outEp, payload, sent, chunkLen, chunkTimeout)
            if (n <= 0) break
            sent += n
        }
        if (sent > 0) lastUsbActivityMs = SystemClock.elapsedRealtime()
        return sent
    }

    private fun performRxPurgeLocked(conn: UsbDeviceConnection, resetValue: Int): Int {
        purgeInFlight = true
        purgeGen.incrementAndGet()
        lastRxObservedNs = 0L
        loggedIdleTimeoutSinceRx = true
        return try {
            val rc = vendorOut(conn, SIO_RESET, resetValue, ftdiChannelIndex)
            if (resetValue == 0 && rc >= 0) {
                lastDataWordValue = lastDataWordValue and 0x4000.inv()
            }
            ring.purge()
            purgeCompletedNs = System.nanoTime()
            purgeInFlight = false
            purgeGen.incrementAndGet()
            rc
        } finally {
            purgeInFlight = false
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
        private const val USB_ENDPOINT_OUT_REQTYPE = UsbConstants.USB_DIR_OUT or UsbConstants.USB_TYPE_STANDARD or 0x02
        private const val USB_REQ_CLEAR_FEATURE = 0x01
        private const val USB_FEATURE_ENDPOINT_HALT = 0x00
        private const val MAX_HALT_RECOVERIES = 3

        private const val SIO_RESET = 0x00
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
    private var ringPurgeGen = 0
    private var eventDWord = 0
    private var pendingWaitEvents = 0
    val overrunDrops = AtomicLong(0)

    fun count(): Int = synchronized(ringLock) { ringCount }

    fun freeSpace(): Int = synchronized(ringLock) { capacity - ringCount }

    fun purgeGeneration(): Int = synchronized(ringLock) { ringPurgeGen }

    fun waitForSpace(
        needed: Int,
        timeoutMs: Long,
        isRunning: () -> Boolean = { true },
    ): Boolean {
        val want = needed.coerceIn(1, capacity)
        synchronized(ringLock) {
            if ((capacity - ringCount) >= want) return true
            val deadlineNs = System.nanoTime() + timeoutMs.coerceAtLeast(0L) * 1_000_000L
            while ((capacity - ringCount) < want && isRunning()) {
                val remNs = deadlineNs - System.nanoTime()
                if (remNs <= 0L) return false
                val waitMs = minOf((remNs + 999_999L) / 1_000_000L, 20L)
                ringLock.wait(waitMs)
            }
            return (capacity - ringCount) >= want
        }
    }

    fun waitForSpace(
        needed: Int,
        timeoutMs: Long,
        running: AtomicBoolean,
        readerGen: AtomicInteger,
        expectedGen: Int,
    ): Boolean {
        val want = needed.coerceIn(1, capacity)
        synchronized(ringLock) {
            if ((capacity - ringCount) >= want) return true
            val deadlineNs = System.nanoTime() + timeoutMs.coerceAtLeast(0L) * 1_000_000L
            while ((capacity - ringCount) < want && running.get() && readerGen.get() == expectedGen) {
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
            return appendLocked(data, 0, data.size)
        }
    }

    fun appendIfPurgeGenMatches(
        data: ByteArray,
        expectedPurgeGen: Int,
        recordRxCharEvent: Boolean = false,
    ): Int = appendIfPurgeGenMatches(data, 0, data.size, expectedPurgeGen, recordRxCharEvent)

    fun appendIfPurgeGenMatches(
        data: ByteArray,
        offset: Int,
        length: Int,
        expectedPurgeGen: Int,
        recordRxCharEvent: Boolean = false,
    ): Int {
        if (length <= 0) return 0
        require(offset >= 0 && length <= data.size - offset)
        synchronized(ringLock) {
            if (ringPurgeGen != expectedPurgeGen) return -1
            return appendLocked(data, offset, length, if (recordRxCharEvent) FtdiD2xxProtocol.FT_EVENT_RXCHAR else 0)
        }
    }

    private fun appendLocked(data: ByteArray, offset: Int, length: Int, eventMask: Int = 0): Int {
        var srcOff = offset
        var len = length
        var dropped = 0
        if (len >= capacity) {
            dropped = ringCount + (len - capacity)
            srcOff = offset + (len - capacity)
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
        if (eventMask != 0) {
            eventDWord = eventDWord or eventMask
            pendingWaitEvents = pendingWaitEvents or eventMask
        }
        ringLock.notifyAll()
        return dropped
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
            val startPurgeGen = ringPurgeGen
            while (ringCount < targetMin && isRunning()) {
                if (ringPurgeGen != startPurgeGen) return ByteArray(0)
                val remNs = deadlineNs - System.nanoTime()
                if (remNs <= 0L) break
                val waitMs = minOf((remNs + 999_999L) / 1_000_000L, 50L)
                ringLock.wait(waitMs)
            }
            if (ringPurgeGen != startPurgeGen) return ByteArray(0)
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
            ringPurgeGen++
            head = 0
            tail = 0
            ringCount = 0
            eventDWord = eventDWord and FtdiD2xxProtocol.FT_EVENT_RXCHAR.inv()
            pendingWaitEvents = pendingWaitEvents and FtdiD2xxProtocol.FT_EVENT_RXCHAR.inv()
            ringLock.notifyAll()
        }
    }

    fun recordEvent(mask: Int) {
        if (mask == 0) return
        synchronized(ringLock) {
            eventDWord = eventDWord or mask
            pendingWaitEvents = pendingWaitEvents or mask
            ringLock.notifyAll()
        }
    }

    fun consumeEvents(): Int = synchronized(ringLock) {
        val ev = eventDWord
        eventDWord = 0
        pendingWaitEvents = pendingWaitEvents and ev.inv()
        ev
    }

    fun consumeStatus(): Pair<Int, Int> = synchronized(ringLock) {
        val ev = eventDWord
        eventDWord = 0
        pendingWaitEvents = pendingWaitEvents and ev.inv()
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
                val cur = (if (ringCount > 0) FtdiD2xxProtocol.FT_EVENT_RXCHAR else 0) or pendingWaitEvents
                val matched = cur and wantMask
                if (matched != 0) {
                    pendingWaitEvents = pendingWaitEvents and matched.inv()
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
