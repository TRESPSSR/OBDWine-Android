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
    private val running = AtomicBoolean(false)
    private val workerGen = AtomicInteger(0)
    @Volatile
    private var lastUsbActivityMs: Long = SystemClock.elapsedRealtime()
    private var connection: UsbDeviceConnection? = null
    private var port: UsbSerialPort? = null
    private var ptyHandle: PtyHandle? = null
    private var com1Symlink: File? = null
    private var threads: List<Thread> = emptyList()

class FtdiPtyUsbTransport {
    private val running = AtomicBoolean(false)
    private var connection: UsbDeviceConnection? = null
    private var port: UsbSerialPort? = null
    private var ptyHandle: PtyHandle? = null
    private var com1Symlink: File? = null
    private var threads: List<Thread> = emptyList()

    val slavePath: String?
        get() = ptyHandle?.slavePath

    fun start(
        context: Context,
        device: UsbDevice,
        winePrefixHostPath: String,
        diagnosticPreset: DiagnosticPreset,
        onLog: (String) -> Unit,
    ): Boolean {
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
        val driver = prober.probeDevice(device) ?: FtdiSerialDriver(device)
        val serialPort = driver.ports.firstOrNull() ?: run {
            onLog("No FTDI serial port exposed on ${device.deviceName}")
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

        return try {
            serialPort.open(conn)
            serialPort.setParameters(9600, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE)
            serialPort.dtr = true
            serialPort.rts = true
            runCatching { conn.controlTransfer(0x40, 0x09, 2, 1, null, 0, 500) }

            val dosdevices = File(winePrefixHostPath, "dosdevices").apply { mkdirs() }
            val com1 = File(dosdevices, "com1")
            if (com1.exists() || runCatching { Os.lstat(com1.absolutePath) }.isSuccess) {
                com1.delete()
            }
            Os.symlink(pty.slavePath, com1.absolutePath)

            connection = conn
            port = serialPort
            ptyHandle = pty
            com1Symlink = com1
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
            stop()
            runCatching { conn.close() }
            runCatching { NativePty.closePty(pty) }
            false
        }
    }

    @Synchronized
    fun onDeviceDetached(onLog: (String) -> Unit) {
        if (!running.get() || (port == null && connection == null)) return
        workerGen.incrementAndGet()
        threads.forEach { it.interrupt() }
        threads = emptyList()
        runCatching { port?.close() }
        runCatching { connection?.close() }
        port = null
        connection = null
        onLog("FTDI serial cable detached; keeping COM1 PTY bridge alive for replug")
    }

    @Synchronized
    fun reattachDevice(
        context: Context,
        device: UsbDevice,
        diagnosticPreset: DiagnosticPreset,
        onLog: (String) -> Unit,
    ): Boolean {
        if (!running.get()) return false
        val pty = ptyHandle ?: return false
        val manager = context.getSystemService(UsbManager::class.java) ?: return false
        if (!manager.hasPermission(device)) return false

        val prober = UsbSerialProber(buildCustomProbeTable())
        val driver = prober.probeDevice(device) ?: FtdiSerialDriver(device)
        val serialPort = driver.ports.firstOrNull() ?: return false
        val conn = manager.openDevice(device) ?: return false

        return try {
            serialPort.open(conn)
            val cur = NativePty.readTermiosState(pty.slaveFd)
            val baud = cur?.baudRate ?: 9600
            val dataBits = cur?.dataBits ?: 8
            val stopBits = if (cur?.stopBits == 2) UsbSerialPort.STOPBITS_2 else UsbSerialPort.STOPBITS_1
            val parity = when (cur?.parity) {
                1 -> UsbSerialPort.PARITY_ODD
                2 -> UsbSerialPort.PARITY_EVEN
                else -> UsbSerialPort.PARITY_NONE
            }
            serialPort.setParameters(baud, dataBits, stopBits, parity)
            serialPort.dtr = cur?.dtr ?: true
            serialPort.rts = cur?.rts ?: true
            runCatching { conn.controlTransfer(0x40, 0x09, 2, 1, null, 0, 500) }

            workerGen.incrementAndGet()
            threads.forEach { it.interrupt() }
            runCatching { port?.close() }
            runCatching { connection?.close() }

            connection = conn
            port = serialPort
            lastUsbActivityMs = SystemClock.elapsedRealtime()
            startWorkers(conn, serialPort, pty, diagnosticPreset == DiagnosticPreset.USB_HID_SERIAL, onLog)
            onLog("FTDI PTY bridge reattached: %04x:%04x -> com1".format(device.vendorId, device.productId))
            true
        } catch (t: Throwable) {
            runCatching { serialPort.close() }
            runCatching { conn.close() }
            onLog("FTDI PTY reattach failed: ${t.message}")
            false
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
        val usbToPty = Thread({
            val buf = ByteArray(1024)
            var fastErrCount = 0
            while (running.get() && workerGen.get() == gen) {
                val t0 = SystemClock.elapsedRealtime()
                try {
                    val n = serialPort.read(buf, 150)
                    if (n > 0) {
                        fastErrCount = 0
                        lastUsbActivityMs = SystemClock.elapsedRealtime()
                        NativePty.write(pty.masterFd, buf, n)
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
                    if (running.get() && workerGen.get() == gen) onLog("FTDI read error: ${e.message}")
                    break
                }
            }
        }, "vagwine-ftdi-rx-$gen").apply { isDaemon = true; start() }

        val ptyToUsb = Thread({
            val buf = ByteArray(1024)
            while (running.get() && workerGen.get() == gen) {
                try {
                    val n = NativePty.pollRead(pty.masterFd, buf, 100)
                    if (n > 0) {
                        lastUsbActivityMs = SystemClock.elapsedRealtime()
                        val packet = buf.copyOf(n)
                        serialPort.write(packet, 500)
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
                    if (running.get() && workerGen.get() == gen) onLog("FTDI write error: ${e.message}")
                    break
                }
            }
        }, "vagwine-ftdi-tx-$gen").apply { isDaemon = true; start() }

        val termiosWatcher = Thread({
            var prev: TermiosSnapshot? = null
            while (running.get() && workerGen.get() == gen) {
                try {
                    val cur = NativePty.readTermiosState(pty.slaveFd)
                    if (cur != null && cur != prev) {
                        val mappedStop = if (cur.stopBits == 2) UsbSerialPort.STOPBITS_2 else UsbSerialPort.STOPBITS_1
                        val mappedParity = when (cur.parity) {
                            1 -> UsbSerialPort.PARITY_ODD
                            2 -> UsbSerialPort.PARITY_EVEN
                            else -> UsbSerialPort.PARITY_NONE
                        }
                        if (prev == null ||
                            cur.baudRate != prev.baudRate ||
                            cur.dataBits != prev.dataBits ||
                            cur.stopBits != prev.stopBits ||
                            cur.parity != prev.parity
                        ) {
                            serialPort.setParameters(cur.baudRate, cur.dataBits, mappedStop, mappedParity)
                            lastUsbActivityMs = SystemClock.elapsedRealtime()
                            if (usbDebug || prev != null) {
                                onLog(
                                    "FTDI line params: baud=${cur.baudRate} ${cur.dataBits}N/${cur.stopBits} parity=${cur.parity}",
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
                        prev = cur
                    }
                    Thread.sleep(20)
                } catch (_: InterruptedException) {
                    break
                } catch (e: Exception) {
                    if (running.get() && workerGen.get() == gen && usbDebug) onLog("FTDI termios watch: ${e.message}")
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
                        conn.controlTransfer(0xC0, 0x05, 0, 1, statusBuf, 2, 1000)
                    }.getOrDefault(-1)
                    if (rc >= 0) {
                        lastUsbActivityMs = SystemClock.elapsedRealtime()
                    }
                }
            }
        }, "vagwine-ftdi-keepalive-$gen").apply { isDaemon = true; start() }

        threads = listOf(usbToPty, ptyToUsb, termiosWatcher, keepaliveThread)
    }

    fun stop() {
        running.set(false)
        workerGen.incrementAndGet()
        threads.forEach { it.interrupt() }
        threads = emptyList()
        runCatching { port?.close() }
        runCatching { connection?.close() }
        ptyHandle?.let { runCatching { NativePty.closePty(it) } }
        com1Symlink?.let { runCatching { it.delete() } }
        port = null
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
        )

        fun matchesCustomFtdiPid(vendorId: Int, productId: Int): Boolean =
            FTDI_PIDS.any { it.first == vendorId && it.second == productId }

        fun buildCustomProbeTable(): ProbeTable = ProbeTable().apply {
            for ((vid, pid) in FTDI_PIDS) {
                addProduct(vid, pid, FtdiSerialDriver::class.java)
            }
        }
    }
}
