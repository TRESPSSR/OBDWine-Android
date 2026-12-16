package io.github.trespssr.vagwine.usb

import android.content.Context
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbManager
import android.system.Os
import com.hoho.android.usbserial.driver.FtdiSerialDriver
import com.hoho.android.usbserial.driver.ProbeTable
import com.hoho.android.usbserial.driver.UsbSerialPort
import com.hoho.android.usbserial.driver.UsbSerialProber
import io.github.trespssr.vagwine.model.DiagnosticPreset
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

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

            val usbDebug = diagnosticPreset == DiagnosticPreset.USB_HID_SERIAL
            onLog(
                "FTDI PTY bridge active: %04x:%04x -> %s -> com1".format(
                    device.vendorId,
                    device.productId,
                    pty.slavePath,
                ),
            )

            val usbToPty = Thread({
                val buf = ByteArray(1024)
                while (running.get()) {
                    try {
                        val n = serialPort.read(buf, 150)
                        if (n > 0) {
                            NativePty.write(pty.masterFd, buf, n)
                            if (usbDebug) {
                                onLog(HidBrokerProtocol.formatHexDump("FTDI IN", buf.copyOf(n)))
                            }
                        }
                    } catch (e: Exception) {
                        if (running.get()) onLog("FTDI read error: ${e.message}")
                        break
                    }
                }
            }, "vagwine-ftdi-rx").apply { isDaemon = true; start() }

            val ptyToUsb = Thread({
                val buf = ByteArray(1024)
                while (running.get()) {
                    try {
                        val n = NativePty.pollRead(pty.masterFd, buf, 100)
                        if (n > 0) {
                            val packet = buf.copyOf(n)
                            serialPort.write(packet, 500)
                            if (usbDebug) {
                                onLog(HidBrokerProtocol.formatHexDump("FTDI OUT", packet))
                            }
                        } else if (n < 0 && running.get()) {
                            onLog("PTY read error errno=$n")
                            break
                        }
                    } catch (e: Exception) {
                        if (running.get()) onLog("FTDI write error: ${e.message}")
                        break
                    }
                }
            }, "vagwine-ftdi-tx").apply { isDaemon = true; start() }

            val termiosWatcher = Thread({
                var prev: TermiosSnapshot? = null
                while (running.get()) {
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
                                if (usbDebug || prev != null) {
                                    onLog(
                                        "FTDI line params: baud=${cur.baudRate} ${cur.dataBits}N/${cur.stopBits} parity=${cur.parity}",
                                    )
                                }
                            }
                            if (prev == null || cur.dtr != prev.dtr) {
                                serialPort.dtr = cur.dtr
                                if (usbDebug) onLog("FTDI DTR=${cur.dtr}")
                            }
                            if (prev == null || cur.rts != prev.rts) {
                                serialPort.rts = cur.rts
                                if (usbDebug) onLog("FTDI RTS=${cur.rts}")
                            }
                            prev = cur
                        }
                        Thread.sleep(20)
                    } catch (_: InterruptedException) {
                        break
                    } catch (e: Exception) {
                        if (running.get() && usbDebug) onLog("FTDI termios watch: ${e.message}")
                    }
                }
            }, "vagwine-ftdi-termios").apply { isDaemon = true; start() }

            threads = listOf(usbToPty, ptyToUsb, termiosWatcher)
            true
        } catch (t: Throwable) {
            onLog("FTDI PTY setup failed: ${t.message}")
            stop()
            runCatching { conn.close() }
            runCatching { NativePty.closePty(pty) }
            false
        }
    }

    fun stop() {
        running.set(false)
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
