package io.github.trespssr.vagwine.usb

import android.content.Context
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbManager
import android.os.SystemClock
import android.system.Os
import com.hoho.android.usbserial.driver.FtdiSerialDriver
import com.hoho.android.usbserial.driver.ProbeTable
import com.hoho.android.usbserial.driver.UsbSerialPort
import com.hoho.android.usbserial.driver.UsbSerialProber
import io.github.trespssr.vagwine.model.DiagnosticPreset
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class FtdiPtyUsbTransport {
    private val lifecycleLock = Any()
    private val running = AtomicBoolean(false)
    private val workerGen = AtomicInteger(0)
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
    private var isFtdiChipset: Boolean = true
    private val termiosLock = Any()
    @Volatile
    private var lastSyncedTermios: TermiosSnapshot? = null
    @Volatile
    private var threads: List<Thread> = emptyList()

    val slavePath: String?
        get() = ptyHandle?.slavePath

    fun currentDeviceId(): Int? = synchronized(lifecycleLock) { activeDevice?.deviceId }

    fun start(
        context: Context,
        device: UsbDevice,
        winePrefixHostPath: String,
        diagnosticPreset: DiagnosticPreset,
        onLog: (String) -> Unit,
    ): Boolean = synchronized(lifecycleLock) {
        if (running.get()) return true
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
        return try {
            serialPort.open(conn)
            serialPort.setParameters(9600, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE)
            serialPort.dtr = true
            serialPort.rts = true
            isFtdiChipset = driver is FtdiSerialDriver
            if (isFtdiChipset) {
                runCatching { conn.controlTransfer(0x40, 0x09, 2, 1, null, 0, 500) }
            }

            val dosdevices = File(winePrefixHostPath, "dosdevices").apply { mkdirs() }
            val com1 = File(dosdevices, "com1")
            if (com1.exists() || runCatching { Os.lstat(com1.absolutePath) }.isSuccess) {
                com1.delete()
            }
            Os.symlink(pty.slavePath, com1.absolutePath)

            activeDevice = device
            connection = conn
            port = serialPort
            ptyHandle = pty
            com1Symlink = com1
            assigned = true
            running.set(true)
            lastUsbActivityMs = SystemClock.elapsedRealtime()

            onLog(
                "FTDI PTY bridge active: %04x:%04x -> %s -> com1".format(
                    device.vendorId,
                    device.productId,
                    pty.slavePath,
                ),
            )
            startWorkers(conn, serialPort, pty, diagnosticPreset == DiagnosticPreset.USB_HID_SERIAL, onLog)
            true
        } catch (t: Throwable) {
            onLog("FTDI PTY setup failed: ${t.message}")
            if (assigned) {
                stop()
            } else {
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
                runCatching { t.join(400L) }
            }
        }
    }

    fun onDeviceDetached(onLog: (String) -> Unit) = synchronized(lifecycleLock) {
        if (!running.get() || (port == null && connection == null)) return
        workerGen.incrementAndGet()
        val prevThreads = threads
        threads = emptyList()
        joinWorkersQuietly(prevThreads)
        ptyHandle?.let { runCatching { NativePty.flushPty(it) } }
        runCatching { port?.close() }
        runCatching { connection?.close() }
        activeDevice = null
        port = null
        connection = null
        onLog("USB serial cable detached; keeping COM1 PTY bridge alive for replug")
    }

    fun reattachDevice(
        context: Context,
        device: UsbDevice,
        diagnosticPreset: DiagnosticPreset,
        onLog: (String) -> Unit,
    ): Boolean = synchronized(lifecycleLock) {
        if (!running.get()) return false
        val pty = ptyHandle ?: return false
        val manager = context.getSystemService(UsbManager::class.java) ?: return false
        if (!manager.hasPermission(device)) return false

        val prober = UsbSerialProber(buildCustomProbeTable())
        val driver = prober.probeDevice(device)
            ?: if (device.vendorId == 0x0403) FtdiSerialDriver(device) else null
        val serialPort = driver?.ports?.firstOrNull() ?: return false
        val conn = manager.openDevice(device) ?: return false

        return try {
            serialPort.open(conn)
            val cur = NativePty.readTermiosState(pty.slaveFd)
            val baud = cur?.baudRate ?: 9600
            val rawBits = cur?.dataBits ?: 8
            val isFtdi = driver is FtdiSerialDriver
            val dataBits = if (isFtdi) rawBits.coerceIn(7, 8) else rawBits.coerceIn(5, 8)
            val stopBits = if (cur?.stopBits == 2) UsbSerialPort.STOPBITS_2 else UsbSerialPort.STOPBITS_1
            val parity = when (cur?.parity) {
                1 -> UsbSerialPort.PARITY_ODD
                2 -> UsbSerialPort.PARITY_EVEN
                else -> UsbSerialPort.PARITY_NONE
            }
            serialPort.setParameters(baud, dataBits, stopBits, parity)
            serialPort.dtr = cur?.dtr ?: true
            serialPort.rts = cur?.rts ?: true
            isFtdiChipset = isFtdi
            if (isFtdiChipset) {
                runCatching { conn.controlTransfer(0x40, 0x09, 2, 1, null, 0, 500) }
            }

            workerGen.incrementAndGet()
            val prevThreads = threads
            threads = emptyList()
            joinWorkersQuietly(prevThreads)
            runCatching { NativePty.flushPty(pty) }
            runCatching { port?.close() }
            runCatching { connection?.close() }

            activeDevice = device
            connection = conn
            port = serialPort
            lastUsbActivityMs = SystemClock.elapsedRealtime()
            startWorkers(conn, serialPort, pty, diagnosticPreset == DiagnosticPreset.USB_HID_SERIAL, onLog)
            onLog("USB serial PTY bridge reattached: %04x:%04x -> com1".format(device.vendorId, device.productId))
            true
        } catch (t: Throwable) {
            runCatching { serialPort.close() }
            runCatching { conn.close() }
            onLog("USB serial PTY reattach failed: ${t.message}")
            false
        }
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
            if (cur == prev) return
            val safeBits = if (isFtdi) cur.dataBits.coerceIn(7, 8) else cur.dataBits.coerceIn(5, 8)
            val mappedStop = if (cur.stopBits == 2) UsbSerialPort.STOPBITS_2 else UsbSerialPort.STOPBITS_1
            val mappedParity = when (cur.parity) {
                1 -> UsbSerialPort.PARITY_ODD
                2 -> UsbSerialPort.PARITY_EVEN
                else -> UsbSerialPort.PARITY_NONE
            }
            if (prev == null ||
                cur.baudRate != prev.baudRate ||
                safeBits != prev.dataBits ||
                cur.stopBits != prev.stopBits ||
                cur.parity != prev.parity
            ) {
                serialPort.setParameters(cur.baudRate, safeBits, mappedStop, mappedParity)
                lastUsbActivityMs = SystemClock.elapsedRealtime()
                if (usbDebug || prev != null) {
                    onLog(
                        "FTDI line params: baud=${cur.baudRate} ${safeBits}N/${cur.stopBits} parity=${cur.parity}",
                    )
                }
            }
            if (prev == null || cur.dtr != prev.dtr) {
                serialPort.dtr = cur.dtr
                lastUsbActivityMs = SystemClock.elapsedRealtime()
                if (usbDebug) onLog("FTDI DTR=${cur.dtr}")
            }
            if (prev == null || cur.rts != prev.rts) {
                serialPort.rts = cur.rts
                lastUsbActivityMs = SystemClock.elapsedRealtime()
                if (usbDebug) onLog("FTDI RTS=${cur.rts}")
            }
            lastSyncedTermios = cur.copy(dataBits = safeBits)
        }
    }

    private fun startWorkers(
        conn: UsbDeviceConnection,
        serialPort: UsbSerialPort,
        pty: PtyHandle,
        usbDebug: Boolean,
        onLog: (String) -> Unit,
    ) {
        val gen = workerGen.incrementAndGet()
        lastSyncedTermios = null
        val usbToPty = Thread({
            val buf = ByteArray(1024)
            var fastErrCount = 0
            var ioErrCount = 0
            while (running.get() && workerGen.get() == gen) {
                val t0 = SystemClock.elapsedRealtime()
                try {
                    val n = serialPort.read(buf, 150)
                    ioErrCount = 0
                    if (n > 0) {
                        fastErrCount = 0
                        lastUsbActivityMs = SystemClock.elapsedRealtime()
                        val wn = NativePty.write(pty.masterFd, buf, n)
                        if (wn < 0 && running.get() && workerGen.get() == gen) {
                            onLog("PTY write error errno=$wn (n=$n)")
                        } else if (wn in 0 until n && running.get() && workerGen.get() == gen && usbDebug) {
                            onLog("PTY partial write: $wn/$n bytes")
                        }
                        if (usbDebug) {
                            onLog(HidBrokerProtocol.formatHexDump("FTDI IN", buf.copyOf(n)))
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
                    if (running.get() && workerGen.get() == gen) {
                        if (ioErrCount <= 2) {
                            try {
                                Thread.sleep(20L)
                            } catch (_: InterruptedException) {
                                break
                            }
                            continue
                        }
                        onLog("USB serial read error: ${e.message}")
                    }
                    break
                }
            }
        }, "vagwine-ftdi-rx-$gen").apply { isDaemon = true; start() }

        val ptyToUsb = Thread({
            val buf = ByteArray(1024)
            val isFtdi = isFtdiChipset
            while (running.get() && workerGen.get() == gen) {
                try {
                    val n = NativePty.pollRead(pty.masterFd, buf, 100)
                    if (n > 0) {
                        runCatching { syncTermiosIfChanged(serialPort, pty, isFtdi, usbDebug, onLog) }
                        lastUsbActivityMs = SystemClock.elapsedRealtime()
                        val packet = buf.copyOf(n)
                        var sent = false
                        var lastErr: Exception? = null
                        for (attempt in 1..3) {
                            if (!running.get() || workerGen.get() != gen) break
                            try {
                                serialPort.write(packet, 500)
                                sent = true
                                break
                            } catch (e: Exception) {
                                lastErr = e
                                if (attempt < 3) {
                                    Thread.sleep(20L)
                                }
                            }
                        }
                        if (!sent && running.get() && workerGen.get() == gen) {
                            onLog("USB serial write error after 3 attempts: ${lastErr?.message}")
                            break
                        }
                        if (usbDebug) {
                            onLog(HidBrokerProtocol.formatHexDump("FTDI OUT", packet))
                        }
                    } else if (n < 0 && running.get() && workerGen.get() == gen) {
                        onLog("PTY read error errno=$n")
                        break
                    }
                } catch (_: InterruptedException) {
                    break
                } catch (e: Exception) {
                    if (running.get() && workerGen.get() == gen) {
                        onLog("USB serial TX error: ${e.message}")
                    }
                    break
                }
            }
        }, "vagwine-ftdi-tx-$gen").apply { isDaemon = true; start() }

        val termiosWatcher = Thread({
            val isFtdi = isFtdiChipset
            while (running.get() && workerGen.get() == gen) {
                try {
                    syncTermiosIfChanged(serialPort, pty, isFtdi, usbDebug, onLog)
                    Thread.sleep(20)
                } catch (_: InterruptedException) {
                    break
                } catch (e: Exception) {
                    if (running.get() && workerGen.get() == gen && usbDebug) onLog("FTDI termios watch: ${e.message}")
                    try {
                        Thread.sleep(20)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            }
        }, "vagwine-ftdi-termios-$gen").apply { isDaemon = true; start() }

        val keepaliveThread = Thread({
            val statusBuf = ByteArray(2)
            while (running.get() && workerGen.get() == gen) {
                try {
                    Thread.sleep(5000L)
                } catch (_: InterruptedException) {
                    break
                }
                if (!running.get() || workerGen.get() != gen) break
                val idleMs = SystemClock.elapsedRealtime() - lastUsbActivityMs
                if (idleMs >= 25_000L) {
                    val rc = runCatching {
                        if (isFtdiChipset) {
                            conn.controlTransfer(0xC0, 0x05, 0, 1, statusBuf, 2, 1000)
                        } else {
                            conn.controlTransfer(0x80, 0x00, 0, 0, statusBuf, 2, 1000)
                        }
                    }.getOrDefault(-1)
                    if (rc >= 0) {
                        lastUsbActivityMs = SystemClock.elapsedRealtime()
                    }
                }
            }
        }, "vagwine-ftdi-keepalive-$gen").apply { isDaemon = true; start() }

        threads = listOf(usbToPty, ptyToUsb, termiosWatcher, keepaliveThread)
    }

    fun stop() = synchronized(lifecycleLock) {
        running.set(false)
        workerGen.incrementAndGet()
        val prevThreads = threads
        threads = emptyList()
        joinWorkersQuietly(prevThreads)
        runCatching { port?.close() }
        runCatching { connection?.close() }
        ptyHandle?.let { runCatching { NativePty.closePty(it) } }
        com1Symlink?.let { runCatching { it.delete() } }
        port = null
        activeDevice = null
        connection = null
        ptyHandle = null
        com1Symlink = null
    }

    companion object {
        val FTDI_PIDS: List<Pair<Int, Int>> = listOf(
            0x0403 to 0xFA24,
            0x0403 to 0xFA20,
            0x0403 to 0xFA23,
            0x0403 to 0xFA25,
            0x0403 to 0xFA30,
            0x0403 to 0x6001,
            0x0403 to 0x6010,
            0x0403 to 0x6011,
            0x0403 to 0x6014,
            0x0403 to 0x6015,
        )

        fun matchesCustomFtdiPid(vendorId: Int, productId: Int): Boolean =
            FTDI_PIDS.any { it.first == vendorId && it.second == productId }

        fun buildCustomProbeTable(): ProbeTable = UsbSerialProber.getDefaultProbeTable().apply {
            for ((vid, pid) in FTDI_PIDS) {
                addProduct(vid, pid, FtdiSerialDriver::class.java)
            }
        }
    }
}
