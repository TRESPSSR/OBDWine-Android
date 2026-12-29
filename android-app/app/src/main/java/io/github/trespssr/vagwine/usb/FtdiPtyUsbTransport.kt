package io.github.trespssr.vagwine.usb

import android.content.Context
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbManager
import android.os.Process
import android.os.SystemClock
import android.system.Os
import com.hoho.android.usbserial.driver.Ch34xSerialDriver
import com.hoho.android.usbserial.driver.FtdiSerialDriver
import com.hoho.android.usbserial.driver.ProbeTable
import com.hoho.android.usbserial.driver.SerialTimeoutException
import com.hoho.android.usbserial.driver.UsbSerialPort
import com.hoho.android.usbserial.driver.UsbSerialProber
import io.github.trespssr.vagwine.model.DiagnosticPreset
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class FtdiPtyUsbTransport {
    private val lifecycleLock = Any()
    private val txSequenceLock = Any()
    private val serialControlLock = Any()
    private val ptyRxLock = Any()
    private val ctrlClientFdLock = Any()
    private val running = AtomicBoolean(false)
    private val attached = AtomicBoolean(false)
    private val workerGen = AtomicInteger(0)
    private val txDirtySincePurge = AtomicBoolean(false)
    private val rxPurgeInFlight = AtomicBoolean(false)
    private val rxPurgeCompletedNs = AtomicLong(System.nanoTime() - 10_000_000_000L)
    @Volatile
    private var lastUsbActivityMs: Long = SystemClock.elapsedRealtime()
    @Volatile
    private var activeDevice: UsbDevice? = null
    @Volatile
    private var connection: UsbDeviceConnection? = null
    @Volatile
    private var port: UsbSerialPort? = null
    @Volatile
    private var ptyHandle: PtyHandle? = null
    @Volatile
    private var com1Symlink: File? = null
    @Volatile
    private var ctrlServerFd: Int = -1
    @Volatile
    private var ctrlSocketPath: String? = null
    @Volatile
    private var isFtdiChipset: Boolean = true
    @Volatile
    private var ftdiChannel: Int = 1
    private val termiosLock = Any()
    @Volatile
    private var lastSyncedTermios: TermiosSnapshot? = null
    @Volatile
    private var threads: List<Thread> = emptyList()
    @Volatile
    private var fastInitCoalescer: KlineFastInitCoalescer? = null
    private val ctrlClientFds = CopyOnWriteArrayList<Int>()
    private val ctrlThreads = CopyOnWriteArrayList<Thread>()
    @Volatile
    private var onUnexpectedDisconnect: ((String) -> Unit)? = null

    val slavePath: String?
        get() = ptyHandle?.slavePath

    val activeCtrlSocketPath: String?
        get() = if (running.get() && attached.get() && ctrlServerFd >= 0) ctrlSocketPath else null

    fun currentDeviceId(): Int? = synchronized(lifecycleLock) { activeDevice?.deviceId }

    fun start(
        context: Context,
        device: UsbDevice,
        winePrefixHostPath: String,
        diagnosticPreset: DiagnosticPreset,
        ctrlSockPath: String? = null,
        onUnexpectedDisconnect: ((String) -> Unit)? = null,
        onLog: (String) -> Unit,
    ): Boolean = synchronized(lifecycleLock) {
        if (running.get()) return true
        this.onUnexpectedDisconnect = onUnexpectedDisconnect
        val manager = context.getSystemService(UsbManager::class.java) ?: run {
            onLog("UsbManager unavailable")
            return false
        }
        if (!manager.hasPermission(device)) {
            onLog("USB permission not granted for ${device.deviceName}")
            return false
        }

        val prober = UsbSerialProber(buildCustomProbeTable())
        val driver = prober.probeDevice(device)
            ?: if (device.vendorId == 0x0403) FtdiSerialDriver(device) else null
        if (driver == null) {
            onLog("Unsupported USB serial chipset %04x:%04x".format(device.vendorId, device.productId))
            return false
        }
        val serialPort = driver.ports.firstOrNull() ?: run {
            onLog("No USB serial port exposed on ${device.deviceName}")
            return false
        }

        val conn = manager.openDevice(device) ?: run {
            onLog("Failed to open USB device ${device.deviceName}")
            return false
        }

        val pty = NativePty.openPty() ?: run {
            onLog("NativePty.openPty() failed")
            conn.close()
            return false
        }

        var assigned = false
        var createdCom1: File? = null
        return try {
            serialPort.open(conn)
            serialPort.setParameters(9600, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE)
            runCatching { serialPort.dtr = true }
                .onFailure { onLog("Serial DTR init unsupported: ${it.message}") }
            runCatching { serialPort.rts = true }
                .onFailure { onLog("Serial RTS init unsupported: ${it.message}") }
            isFtdiChipset = driver is FtdiSerialDriver
            ftdiChannel = (serialPort.portNumber + 1).coerceAtLeast(1)
            if (isFtdiChipset) {
                runCatching { conn.controlTransfer(0x40, 0x09, 1, ftdiChannel, null, 0, 500) }
            }

            val dosdevices = File(winePrefixHostPath, "dosdevices").apply { mkdirs() }
            val com1 = File(dosdevices, "com1")
            if (com1.exists() || runCatching { Os.lstat(com1.absolutePath) }.isSuccess) {
                com1.delete()
            }
            Os.symlink(pty.slavePath, com1.absolutePath)
            createdCom1 = com1

            var boundCtrlFd = -1
            if (!ctrlSockPath.isNullOrBlank()) {
                File(ctrlSockPath).parentFile?.mkdirs()
                boundCtrlFd = NativePty.bindUnixServer(ctrlSockPath)
                if (boundCtrlFd < 0) {
                    onLog("Failed to bind serial control socket at $ctrlSockPath (errno=$boundCtrlFd)")
                    runCatching { com1.delete() }
                    runCatching { serialPort.close() }
                    runCatching { conn.close() }
                    runCatching { NativePty.closePty(pty) }
                    return false
                }
            }

            activeDevice = device
            connection = conn
            port = serialPort
            ptyHandle = pty
            com1Symlink = com1
            ctrlServerFd = boundCtrlFd
            ctrlSocketPath = if (boundCtrlFd >= 0) ctrlSockPath else null
            assigned = true
            attached.set(true)
            running.set(true)
            lastUsbActivityMs = SystemClock.elapsedRealtime()

            onLog(
                "FTDI PTY bridge active: %04x:%04x -> %s -> com1".format(
                    device.vendorId,
                    device.productId,
                    pty.slavePath,
                ),
            )
            if (boundCtrlFd >= 0) {
                onLog("Serial control socket active: $ctrlSockPath")
            }
            startWorkers(
                conn = conn,
                serialPort = serialPort,
                pty = pty,
                ctrlFd = boundCtrlFd,
                usbDebug = diagnosticPreset == DiagnosticPreset.USB_HID_SERIAL,
                onLog = onLog,
            )
            true
        } catch (t: Throwable) {
            onLog("FTDI PTY setup failed: ${t.message}")
            if (assigned) {
                stop()
            } else {
                createdCom1?.let { runCatching { it.delete() } }
                runCatching { serialPort.close() }
                runCatching { conn.close() }
                runCatching { NativePty.closePty(pty) }
            }
            false
        }
    }

    private fun joinWorkersQuietly(list: List<Thread>) {
        for (t in list) {
            if (t !== Thread.currentThread()) {
                runCatching { t.interrupt() }
            }
        }
        for (t in list) {
            if (t !== Thread.currentThread() && t.isAlive) {
                runCatching { t.join(3000L) }
            }
        }
    }

    private fun teardownWorkersAndUsbLocked(flushPty: Boolean) {
        attached.set(false)
        workerGen.incrementAndGet()
        val prevCoalescer = fastInitCoalescer
        fastInitCoalescer = null
        // Wake and cancel the coalescer timer before joining baseThreads (which includes it).
        prevCoalescer?.close()
        val baseThreads = threads
        threads = emptyList()
        val prevCtrlFd = ctrlServerFd
        val prevCtrlPath = ctrlSocketPath
        ctrlServerFd = -1
        ctrlSocketPath = null
        if (prevCtrlFd >= 0) {
            NativePty.shutdownFd(prevCtrlFd)
        }
        // Join accept + data + keepalive workers first so ctrlAccept cannot spawn new ctrlThreads.
        joinWorkersQuietly(baseThreads)
        // Wake active control clients under ctrlClientFdLock so closeCtrlClient() cannot close+reuse
        // an FD concurrently with shutdownFd().
        synchronized(ctrlClientFdLock) {
            ctrlClientFds.forEach { NativePty.shutdownFd(it) }
        }
        val prevCtrlThreads = ctrlThreads.toList()
        ctrlThreads.clear()
        joinWorkersQuietly(prevCtrlThreads)
        if (prevCtrlFd >= 0) {
            NativePty.closeFd(prevCtrlFd)
        }
        val clientsToClose = synchronized(ctrlClientFdLock) {
            val copy = ctrlClientFds.toList()
            ctrlClientFds.clear()
            copy
        }
        clientsToClose.forEach { NativePty.closeFd(it) }
        prevCtrlPath?.let { runCatching { File(it).delete() } }
        synchronized(serialControlLock) {
            val prevPort = port
            val prevConn = connection
            activeDevice = null
            port = null
            connection = null
            runCatching { prevPort?.close() }
            runCatching { prevConn?.close() }
        }
        if (flushPty) {
            ptyHandle?.let { runCatching { NativePty.flushPty(it) } }
        }
    }

    fun onDeviceDetached(onLog: (String) -> Unit) = synchronized(lifecycleLock) {
        if (!running.get() || (!attached.get() && port == null && connection == null)) return
        teardownWorkersAndUsbLocked(flushPty = true)
        onLog("USB serial cable detached; locked out for this session (restart required)")
    }

    private fun syncTermiosIfChanged(
        serialPort: UsbSerialPort,
        pty: PtyHandle,
        isFtdi: Boolean,
        usbDebug: Boolean,
        onLog: (String) -> Unit,
    ) {
        val cur = NativePty.readTermiosState(pty.slaveFd) ?: return
        synchronized(termiosLock) {
            val prev = lastSyncedTermios
            val safeBits = if (isFtdi) cur.dataBits.coerceIn(7, 8) else cur.dataBits.coerceIn(5, 8)
            val normalized = cur.copy(dataBits = safeBits)
            if (normalized == prev) return
            val mappedStop = if (cur.stopBits == 2) UsbSerialPort.STOPBITS_2 else UsbSerialPort.STOPBITS_1
            val mappedParity = when (cur.parity) {
                1 -> UsbSerialPort.PARITY_ODD
                2 -> UsbSerialPort.PARITY_EVEN
                else -> UsbSerialPort.PARITY_NONE
            }
            synchronized(serialControlLock) {
                if (!attached.get() || port !== serialPort) return
                if (prev == null ||
                    normalized.baudRate != prev.baudRate ||
                    normalized.dataBits != prev.dataBits ||
                    normalized.stopBits != prev.stopBits ||
                    normalized.parity != prev.parity
                ) {
                    serialPort.setParameters(normalized.baudRate, normalized.dataBits, mappedStop, mappedParity)
                    lastUsbActivityMs = SystemClock.elapsedRealtime()
                    if (usbDebug || prev != null) {
                        onLog(
                            "FTDI line params: baud=${normalized.baudRate} ${normalized.dataBits}N/${normalized.stopBits} parity=${normalized.parity}",
                        )
                    }
                }
                if (prev == null || normalized.dtr != prev.dtr) {
                    runCatching { serialPort.dtr = normalized.dtr }
                        .onSuccess {
                            lastUsbActivityMs = SystemClock.elapsedRealtime()
                            if (usbDebug) onLog("FTDI DTR=${normalized.dtr}")
                        }
                        .onFailure {
                            if (usbDebug) onLog("FTDI DTR unsupported: ${it.message}")
                        }
                }
                if (prev == null || normalized.rts != prev.rts) {
                    runCatching { serialPort.rts = normalized.rts }
                        .onSuccess {
                            lastUsbActivityMs = SystemClock.elapsedRealtime()
                            if (usbDebug) onLog("FTDI RTS=${normalized.rts}")
                        }
                        .onFailure {
                            if (usbDebug) onLog("FTDI RTS unsupported: ${it.message}")
                        }
                }
            }
            lastSyncedTermios = normalized
        }
    }

    private fun buildHardwareOps(
        serialPort: UsbSerialPort,
        pty: PtyHandle,
    ): SerialHardwareOps = object : SerialHardwareOps {
        override fun isAttached(): Boolean =
            running.get() && attached.get() && port === serialPort && connection != null

        override fun setParameters(baudRate: Int, dataBits: Int, stopBitsWin: Int, parityWin: Int) {
            val mappedStop = when (stopBitsWin) {
                SerialCtrlProtocol.STOPBITS_1_5 -> UsbSerialPort.STOPBITS_1_5
                SerialCtrlProtocol.STOPBITS_2 -> UsbSerialPort.STOPBITS_2
                else -> UsbSerialPort.STOPBITS_1
            }
            val mappedParity = when (parityWin) {
                SerialCtrlProtocol.PARITY_ODD -> UsbSerialPort.PARITY_ODD
                SerialCtrlProtocol.PARITY_EVEN -> UsbSerialPort.PARITY_EVEN
                SerialCtrlProtocol.PARITY_MARK -> UsbSerialPort.PARITY_MARK
                SerialCtrlProtocol.PARITY_SPACE -> UsbSerialPort.PARITY_SPACE
                else -> UsbSerialPort.PARITY_NONE
            }
            synchronized(serialControlLock) {
                check(isAttached()) { "USB serial device detached" }
                serialPort.setParameters(baudRate, dataBits, mappedStop, mappedParity)
                lastUsbActivityMs = SystemClock.elapsedRealtime()
            }
        }

        override fun setBreak(enabled: Boolean) {
            synchronized(serialControlLock) {
                check(isAttached()) { "USB serial device detached" }
                serialPort.setBreak(enabled)
                if (enabled) {
                    txDirtySincePurge.set(false)
                }
                lastUsbActivityMs = SystemClock.elapsedRealtime()
            }
        }

        override fun setDtr(enabled: Boolean) {
            synchronized(serialControlLock) {
                check(isAttached()) { "USB serial device detached" }
                serialPort.dtr = enabled
                lastUsbActivityMs = SystemClock.elapsedRealtime()
            }
        }

        override fun setRts(enabled: Boolean) {
            synchronized(serialControlLock) {
                check(isAttached()) { "USB serial device detached" }
                serialPort.rts = enabled
                lastUsbActivityMs = SystemClock.elapsedRealtime()
            }
        }

        override fun getControlLineBits(): Int {
            val lines = synchronized(serialControlLock) {
                check(isAttached()) { "USB serial device detached" }
                serialPort.controlLines.also { lastUsbActivityMs = SystemClock.elapsedRealtime() }
            }
            var bits = 0
            if (lines.contains(UsbSerialPort.ControlLine.DTR)) bits = bits or SerialCtrlProtocol.MODEM_DTR
            if (lines.contains(UsbSerialPort.ControlLine.RTS)) bits = bits or SerialCtrlProtocol.MODEM_RTS
            if (lines.contains(UsbSerialPort.ControlLine.CTS)) bits = bits or SerialCtrlProtocol.MODEM_CTS
            if (lines.contains(UsbSerialPort.ControlLine.DSR)) bits = bits or SerialCtrlProtocol.MODEM_DSR
            if (lines.contains(UsbSerialPort.ControlLine.RI)) bits = bits or SerialCtrlProtocol.MODEM_RI
            if (lines.contains(UsbSerialPort.ControlLine.CD)) bits = bits or SerialCtrlProtocol.MODEM_CD
            return bits
        }

        override fun purgeHwBuffers(purgeWrite: Boolean, purgeRead: Boolean) {
            synchronized(serialControlLock) {
                check(isAttached()) { "USB serial device detached" }
                val hwPurgeWrite = shouldPurgeHardwareTx(
                    purgeWrite = purgeWrite,
                    txDirtySincePurge = txDirtySincePurge.get(),
                )
                if (hwPurgeWrite) {
                    // Clear before HW TX purge so a concurrent ptyToUsb write re-marks it dirty.
                    txDirtySincePurge.set(false)
                }
                if (purgeRead) {
                    rxPurgeInFlight.set(true)
                }
                try {
                    if (hwPurgeWrite || purgeRead) {
                        serialPort.purgeHwBuffers(hwPurgeWrite, purgeRead)
                        lastUsbActivityMs = SystemClock.elapsedRealtime()
                    }
                } catch (e: Exception) {
                    if (hwPurgeWrite && e !is UnsupportedOperationException) {
                        txDirtySincePurge.set(true)
                    }
                    throw e
                } finally {
                    // Flush PTY buffers AFTER USB HW purge (even if HW purge throws UnsupportedOperationException)
                    // so stale bytes pumped between Wine's tcflush and HW purge are cleared.
                    // Lock ordering: lifecycleLock -> stateLock -> txSequenceLock -> serialControlLock -> ptyRxLock.
                    if (purgeRead) {
                        synchronized(ptyRxLock) {
                            NativePty.flushPty(pty, flushTx = purgeWrite, flushRx = true)
                            rxPurgeCompletedNs.set(System.nanoTime())
                            rxPurgeInFlight.set(false)
                        }
                    } else if (purgeWrite) {
                        NativePty.flushPty(pty, flushTx = true, flushRx = false)
                    }
                }
            }
        }

        override fun flushPtyOnly(flushTx: Boolean, flushRx: Boolean) {
            if (flushRx) {
                synchronized(ptyRxLock) {
                    NativePty.flushPty(pty, flushTx = flushTx, flushRx = true)
                }
            } else if (flushTx) {
                NativePty.flushPty(pty, flushTx = true, flushRx = false)
            }
        }
    }

    private fun buildCoalescerOps(
        serialPort: UsbSerialPort,
        pty: PtyHandle,
    ): CoalescerHardwareOps = object : CoalescerHardwareOps {
        override fun isAttached(): Boolean =
            running.get() && attached.get() && port === serialPort && connection != null

        override fun onActivity() {
            lastUsbActivityMs = SystemClock.elapsedRealtime()
        }

        override fun setBreak(enabled: Boolean) {
            synchronized(serialControlLock) {
                check(isAttached()) { "USB serial device detached" }
                serialPort.setBreak(enabled)
                if (enabled) {
                    txDirtySincePurge.set(false)
                }
                lastUsbActivityMs = SystemClock.elapsedRealtime()
            }
        }

        override fun beginRxPurgeGate() {
            synchronized(ptyRxLock) {
                rxPurgeInFlight.set(true)
            }
        }

        override fun completeRxPurge() {
            var shouldFlushAndStamp = false
            synchronized(serialControlLock) {
                check(isAttached()) { "USB serial device detached" }
                try {
                    serialPort.purgeHwBuffers(false, true)
                    lastUsbActivityMs = SystemClock.elapsedRealtime()
                    shouldFlushAndStamp = true
                } catch (e: UnsupportedOperationException) {
                    shouldFlushAndStamp = true
                    throw e
                } finally {
                    if (shouldFlushAndStamp) {
                        synchronized(ptyRxLock) {
                            NativePty.flushPty(pty, flushTx = false, flushRx = true)
                            rxPurgeCompletedNs.set(System.nanoTime())
                            rxPurgeInFlight.set(false)
                        }
                    }
                }
            }
        }

        override fun endRxPurgeGate() {
            synchronized(ptyRxLock) {
                rxPurgeInFlight.set(false)
            }
        }

        override fun flushPtyOnly(flushTx: Boolean, flushRx: Boolean) {
            if (flushRx) {
                synchronized(ptyRxLock) {
                    NativePty.flushPty(pty, flushTx = flushTx, flushRx = true)
                }
            } else if (flushTx) {
                NativePty.flushPty(pty, flushTx = true, flushRx = false)
            }
        }

        override fun drainPendingTx(maxBytes: Int): ByteArray {
            if (maxBytes <= 0 || !isAttached()) return ByteArray(0)
            val acc = ByteArray(maxBytes)
            var total = 0
            while (total < maxBytes && isAttached()) {
                val remaining = maxBytes - total
                val tmp = ByteArray(remaining)
                val n = NativePty.pollRead(pty.masterFd, tmp, 0)
                if (n <= 0) break
                val copyLen = n.coerceAtMost(remaining)
                System.arraycopy(tmp, 0, acc, total, copyLen)
                total += copyLen
            }
            return if (total == maxBytes) acc else acc.copyOf(total)
        }

        override fun writeFrame(packet: ByteArray): WriteAttemptResult {
            if (!isAttached()) {
                return WriteAttemptResult(WriteOutcome.ABORTED, "USB serial device detached")
            }
            lastUsbActivityMs = SystemClock.elapsedRealtime()
            txDirtySincePurge.set(true)
            return try {
                serialPort.write(packet, 2500)
                WriteAttemptResult(WriteOutcome.OK)
            } catch (e: SerialTimeoutException) {
                WriteAttemptResult(
                    WriteOutcome.TIMEOUT,
                    "USB serial write timeout (no retry to protect framing): ${e.message}",
                )
            } catch (e: Exception) {
                WriteAttemptResult(
                    WriteOutcome.FAILED,
                    "USB serial write error (no retry to protect framing): ${e.message}",
                )
            }
        }
    }

    private fun closeCtrlClient(fd: Int) {
        synchronized(ctrlClientFdLock) {
            if (ctrlClientFds.remove(fd)) {
                NativePty.closeFd(fd)
            }
        }
    }

    private fun boostBridgeThreadPriority() {
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
        runCatching { NativePty.setTimerSlackNs(1L) }
    }

    private fun startCtrlClient(
        gen: Int,
        clientFd: Int,
        dispatcher: SerialCtrlDispatcher,
        onLog: (String) -> Unit,
    ) {
        lateinit var t: Thread
        t = Thread({
            boostBridgeThreadPriority()
            try {
                val reqBuf = ByteArray(SerialCtrlProtocol.FRAME_BYTES)
                val respBuf = ByteArray(SerialCtrlProtocol.FRAME_BYTES)
                while (running.get() && attached.get() && workerGen.get() == gen) {
                    val r = NativePty.readExact(clientFd, reqBuf, 0, reqBuf.size, 250)
                    if (r == -110) continue // ETIMEDOUT: re-check running flag
                    if (r != reqBuf.size) break
                    val req = SerialCtrlProtocol.decodeRequest(reqBuf)
                    val result = if (req == null) {
                        DispatchResult(SerialCtrlResponse(SerialCtrlProtocol.ERR_EINVAL))
                    } else {
                        dispatcher.handleDeferred(req)
                    }
                    SerialCtrlProtocol.encodeResponseInto(result.response, respBuf)
                    val sent = NativePty.writeAll(clientFd, respBuf, 0, respBuf.size)
                    result.logMessage?.let { msg -> msg.lineSequence().forEach(onLog) }
                    if (sent != respBuf.size || req == null) break
                }
            } finally {
                closeCtrlClient(clientFd)
                ctrlThreads.remove(t)
            }
        }, "vagwine-serial-ctrl-c-$gen-$clientFd").apply { isDaemon = true }
        ctrlThreads += t
        t.start()
    }

    private fun startWorkers(
        conn: UsbDeviceConnection,
        serialPort: UsbSerialPort,
        pty: PtyHandle,
        ctrlFd: Int,
        usbDebug: Boolean,
        onLog: (String) -> Unit,
    ) {
        val gen = workerGen.incrementAndGet()
        val ctrlActive = ctrlFd >= 0
        lastSyncedTermios = null
        txDirtySincePurge.set(false)
        rxPurgeInFlight.set(false)
        rxPurgeCompletedNs.set(System.nanoTime() - 10_000_000_000L)
        // Gate coalescer arming to FTDI only so CH34x/CDC-ACM retain synchronous ERR_ENOTSUP on BREAK.
        val coalescer = if (ctrlActive && isFtdiChipset) {
            KlineFastInitCoalescer(
                ops = buildCoalescerOps(serialPort, pty),
                clock = NativeMonotonicClock,
                txSequenceLock = txSequenceLock,
                usbDebug = usbDebug,
                isStillActive = { running.get() && attached.get() && workerGen.get() == gen && port === serialPort },
                onLog = onLog,
                onUnexpectedDisconnect = { reason -> onUnexpectedDisconnect?.invoke(reason) },
            ).also { fastInitCoalescer = it }
        } else {
            fastInitCoalescer = null
            null
        }
        val usbToPty = Thread({
            boostBridgeThreadPriority()
            val buf = ByteArray(1024)
            var fastErrCount = 0
            var ioErrCount = 0
            while (running.get() && attached.get() && workerGen.get() == gen) {
                val t0 = SystemClock.elapsedRealtime()
                try {
                    val n = serialPort.read(buf, 150)
                    val readDoneNs = System.nanoTime()
                    ioErrCount = 0
                    if (n > 0) {
                        fastErrCount = 0
                        lastUsbActivityMs = SystemClock.elapsedRealtime()
                        var dropped = false
                        var written = 0
                        var writeFailed = false
                        var writeErrCode: Int? = null
                        synchronized(ptyRxLock) {
                            if (shouldDropRxAfterPurge(readDoneNs, rxPurgeInFlight.get(), rxPurgeCompletedNs.get())) {
                                dropped = true
                            } else {
                                while (written < n && running.get() && attached.get() && workerGen.get() == gen) {
                                    val rem = n - written
                                    val wn = NativePty.write(pty.masterFd, buf, written, rem)
                                    if (wn < 0) {
                                        writeErrCode = wn
                                        writeFailed = true
                                        break
                                    }
                                    if (wn == 0) {
                                        writeErrCode = 0
                                        writeFailed = true
                                        break
                                    }
                                    written += wn
                                }
                            }
                        }
                        if (dropped) {
                            if (usbDebug) {
                                onLog("FTDI IN dropped $n stale byte(s) after RX purge")
                            }
                        } else {
                            coalescer?.onRxObserved()
                            val errCode = writeErrCode
                            if (errCode != null) {
                                if (errCode < 0) {
                                    onLog("PTY write error errno=$errCode (n=$n, written=$written)")
                                } else {
                                    onLog("PTY write stalled at $written/$n bytes")
                                }
                            }
                            if (writeFailed && running.get() && attached.get() && workerGen.get() == gen && usbDebug) {
                                onLog("PTY partial write stopped at $written/$n bytes")
                            }
                            if (usbDebug) {
                                onLog(HidBrokerProtocol.formatHexDump("FTDI IN", buf.copyOf(n)))
                            }
                        }
                    } else if (SystemClock.elapsedRealtime() - t0 < 5L) {
                        fastErrCount++
                        Thread.sleep(if (fastErrCount >= 5) 50L else 15L)
                    } else {
                        fastErrCount = 0
                    }
                } catch (_: InterruptedException) {
                    break
                } catch (e: Exception) {
                    ioErrCount++
                    if (running.get() && attached.get() && workerGen.get() == gen) {
                        if (ioErrCount <= 5) {
                            try {
                                Thread.sleep(25L)
                            } catch (_: InterruptedException) {
                                break
                            }
                            continue
                        }
                        onLog("USB serial read error: ${e.message}")
                        onUnexpectedDisconnect?.invoke("USB serial read error: ${e.message}")
                    }
                    break
                }
            }
        }, "vagwine-ftdi-rx-$gen").apply { isDaemon = true; start() }

        val ptyToUsb = Thread({
            boostBridgeThreadPriority()
            val buf = ByteArray(1024)
            val isFtdi = isFtdiChipset
            while (running.get() && attached.get() && workerGen.get() == gen) {
                try {
                    val n = NativePty.pollRead(pty.masterFd, buf, 100)
                    if (n > 0) {
                        // When the serial control socket is active, never stomp baud/line state from PTY termios.
                        if (!ctrlActive) {
                            runCatching { syncTermiosIfChanged(serialPort, pty, isFtdi, usbDebug, onLog) }
                        }
                        val packet = buf.copyOf(n)
                        if (coalescer != null) {
                            val result = coalescer.interceptWrite(packet)
                            when (result.outcome) {
                                WriteOutcome.OK -> {
                                    if (usbDebug) {
                                        onLog(HidBrokerProtocol.formatHexDump("FTDI OUT", result.sentPacket ?: packet))
                                    }
                                }
                                WriteOutcome.TIMEOUT,
                                WriteOutcome.ABORTED,
                                -> continue
                                WriteOutcome.FAILED -> break
                            }
                        } else {
                            lastUsbActivityMs = SystemClock.elapsedRealtime()
                            txDirtySincePurge.set(true)
                            try {
                                serialPort.write(packet, 2500)
                            } catch (e: SerialTimeoutException) {
                                if (running.get() && attached.get() && workerGen.get() == gen) {
                                    // Never resend TX bytes from byte 0 (ECU K-Line frame safety), and never lock out on timeout.
                                    onLog("USB serial write timeout (no retry to protect framing): ${e.message}")
                                }
                                continue
                            } catch (e: Exception) {
                                if (running.get() && attached.get() && workerGen.get() == gen) {
                                    // Never blindly resend from byte 0 on IO error (ECU K-Line frame safety).
                                    onLog("USB serial write error (no retry to protect framing): ${e.message}")
                                    onUnexpectedDisconnect?.invoke("USB serial write error: ${e.message}")
                                }
                                break
                            }
                            if (usbDebug) {
                                onLog(HidBrokerProtocol.formatHexDump("FTDI OUT", packet))
                            }
                        }
                    } else if (n < 0 && running.get() && attached.get() && workerGen.get() == gen) {
                        onLog("PTY read error errno=$n")
                        onUnexpectedDisconnect?.invoke("PTY read error errno=$n")
                        break
                    }
                } catch (_: InterruptedException) {
                    break
                } catch (e: Exception) {
                    if (running.get() && attached.get() && workerGen.get() == gen) {
                        onLog("USB serial TX error: ${e.message}")
                        onUnexpectedDisconnect?.invoke("USB serial TX error: ${e.message}")
                    }
                    break
                }
            }
        }, "vagwine-ftdi-tx-$gen").apply { isDaemon = true; start() }

        val workerList = mutableListOf(usbToPty, ptyToUsb)
        if (coalescer != null) {
            workerList += coalescer.startTimerThread("vagwine-kline-timer-$gen") {
                boostBridgeThreadPriority()
            }
        }

        if (ctrlActive) {
            val dispatcher = SerialCtrlDispatcher(
                ops = buildHardwareOps(serialPort, pty),
                usbDebug = usbDebug,
                onLog = onLog,
                coalescer = coalescer,
                initialHwParams = SerialCtrlDispatcher.AppliedParams(
                    baudRate = 9600,
                    dataBits = 8,
                    stopBitsWin = SerialCtrlProtocol.STOPBITS_1,
                    parityWin = SerialCtrlProtocol.PARITY_NONE,
                ),
            )
            val ctrlAccept = Thread({
                while (running.get() && attached.get() && workerGen.get() == gen) {
                    val clientFd = NativePty.acceptUnixClient(ctrlFd, 250)
                    if (clientFd >= 0) {
                        val accepted = synchronized(ctrlClientFdLock) {
                            if (!running.get() || !attached.get() || workerGen.get() != gen) {
                                false
                            } else {
                                ctrlClientFds += clientFd
                                true
                            }
                        }
                        if (!accepted) {
                            NativePty.closeFd(clientFd)
                            break
                        }
                        startCtrlClient(gen, clientFd, dispatcher, onLog)
                    } else if (clientFd == -11 || clientFd == -4) {
                        continue // EAGAIN (timeout or SO_PEERCRED reject) / EINTR
                    } else {
                        if (running.get() && attached.get() && workerGen.get() == gen) {
                            onLog("Serial control accept stopped (errno=$clientFd)")
                        }
                        break
                    }
                }
            }, "vagwine-serial-ctrl-accept-$gen").apply { isDaemon = true; start() }
            workerList += ctrlAccept
        } else {
            val termiosWatcher = Thread({
                val isFtdi = isFtdiChipset
                while (running.get() && attached.get() && workerGen.get() == gen) {
                    try {
                        syncTermiosIfChanged(serialPort, pty, isFtdi, usbDebug, onLog)
                        Thread.sleep(20)
                    } catch (_: InterruptedException) {
                        break
                    } catch (e: Exception) {
                        if (running.get() && attached.get() && workerGen.get() == gen && usbDebug) {
                            onLog("FTDI termios watch: ${e.message}")
                        }
                        try {
                            Thread.sleep(20)
                        } catch (_: InterruptedException) {
                            break
                        }
                    }
                }
            }, "vagwine-ftdi-termios-$gen").apply { isDaemon = true; start() }
            workerList += termiosWatcher
        }

        val keepaliveThread = Thread({
            val statusBuf = ByteArray(2)
            val channel = ftdiChannel
            while (running.get() && attached.get() && workerGen.get() == gen) {
                try {
                    Thread.sleep(5000L)
                } catch (_: InterruptedException) {
                    break
                }
                if (!running.get() || !attached.get() || workerGen.get() != gen) break
                val idleMs = SystemClock.elapsedRealtime() - lastUsbActivityMs
                if (idleMs >= 25_000L) {
                    val rc = runCatching {
                        synchronized(serialControlLock) {
                            if (!attached.get() || connection !== conn) return@synchronized -1
                            if (isFtdiChipset) {
                                conn.controlTransfer(0xC0, 0x05, 0, channel, statusBuf, 2, 1000)
                            } else {
                                conn.controlTransfer(0x80, 0x00, 0, 0, statusBuf, 2, 1000)
                            }
                        }
                    }.getOrDefault(-1)
                    if (rc >= 0) {
                        lastUsbActivityMs = SystemClock.elapsedRealtime()
                    }
                }
            }
        }, "vagwine-ftdi-keepalive-$gen").apply { isDaemon = true; start() }
        workerList += keepaliveThread

        threads = workerList
    }

    fun stop() = synchronized(lifecycleLock) {
        running.set(false)
        teardownWorkersAndUsbLocked(flushPty = false)
        ptyHandle?.let { runCatching { NativePty.closePty(it) } }
        com1Symlink?.let { runCatching { it.delete() } }
        ptyHandle = null
        com1Symlink = null
    }

    companion object {
        val FTDI_PIDS: List<Pair<Int, Int>> = listOf(
            0x0403 to 0xFA24,
            0x0403 to 0xFA20,
            0x0403 to 0xFA21,
            0x0403 to 0xFA22,
            0x0403 to 0xFA23,
            0x0403 to 0xFA25,
            0x0403 to 0xFA26,
            0x0403 to 0xFA30,
            0x0403 to 0xFA3E,
            0x0403 to 0xFA3F,
            0x0403 to 0x6001,
            0x0403 to 0x6010,
            0x0403 to 0x6011,
            0x0403 to 0x6014,
            0x0403 to 0x6015,
            0x0403 to 0x4F50,
            0x0403 to 0xCC4D,
            0x0403 to 0xCC48,
        )

        val EXTRA_CH34X_PIDS: List<Pair<Int, Int>> = listOf(
            0x1A86 to 0x7522, // CH340K
        )

        fun matchesCustomFtdiPid(vendorId: Int, productId: Int): Boolean =
            FTDI_PIDS.any { it.first == vendorId && it.second == productId }

        fun shouldPurgeHardwareTx(purgeWrite: Boolean, txDirtySincePurge: Boolean): Boolean =
            purgeWrite && txDirtySincePurge

        fun shouldDropRxAfterPurge(
            readDoneNs: Long,
            purgeInFlight: Boolean,
            rxPurgeCompletedNs: Long,
        ): Boolean = purgeInFlight || (readDoneNs - rxPurgeCompletedNs) < 0L

        fun buildCustomProbeTable(): ProbeTable = UsbSerialProber.getDefaultProbeTable().apply {
            for ((vid, pid) in FTDI_PIDS) {
                addProduct(vid, pid, FtdiSerialDriver::class.java)
            }
            for ((vid, pid) in EXTRA_CH34X_PIDS) {
                addProduct(vid, pid, Ch34xSerialDriver::class.java)
            }
        }
    }
}
