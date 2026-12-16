package io.github.trespssr.vagwine.core

import android.content.Context
import io.github.trespssr.vagwine.model.AppSettings
import io.github.trespssr.vagwine.model.CableType
import io.github.trespssr.vagwine.model.ProbeStageResult
import io.github.trespssr.vagwine.usb.AndroidUsbManagerTransport
import io.github.trespssr.vagwine.usb.FtdiD2xxBroker
import io.github.trespssr.vagwine.usb.FtdiPtyUsbTransport
import io.github.trespssr.vagwine.usb.HidBrokerUsbTransport
import io.github.trespssr.vagwine.x11.X11Host
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

object SixStageProbeRunner {
    suspend fun runNonRootProbe(
        context: Context,
        settings: AppSettings,
        x11Host: X11Host,
        androidUsb: AndroidUsbManagerTransport,
        onLog: (String) -> Unit,
    ): List<ProbeStageResult> {
        val stages = mutableListOf<ProbeStageResult>()
        val rootfs = File(settings.effectiveRootfsPath(context))
        NonRootRuntimeBootstrapper.extractShims(context, rootfs)
        NonRootRuntimeBootstrapper.ensureHostsAndResolvConf(rootfs, settings.allowNet)

        // Stage 1: execve + box64 -v
        val box64Out = mutableListOf<String>()
        val s1Rc = DirectGlibcRuntime.runBox64Command(
            context = context,
            settings = settings,
            box64Args = listOf("-v"),
            timeoutMs = 15_000L,
            onLog = { line ->
                box64Out += line
                onLog(line)
            },
        )
        val joinedBox64 = box64Out.joinToString("\n")
        val s1Ok = s1Rc == 0 && joinedBox64.contains("Dynarec", ignoreCase = true)
        val s1Result = ProbeStageResult(
            stage = 1,
            name = "execve + Box64",
            passed = s1Ok,
            detail = if (s1Ok) box64Out.firstOrNull().orEmpty() else "rc=$s1Rc $joinedBox64".trim(),
        )
        stages += s1Result
        onLog("[probe] Stage 1 (${if (s1Ok) "PASS" else "FAIL"}): ${s1Result.detail}")

        // Stage 2: Wine 11.18 WoW64 (system32/cmd.exe + syswow64/cmd.exe)
        val wineVerOut = mutableListOf<String>()
        DirectGlibcRuntime.runBox64WineCommand(
            context = context,
            settings = settings,
            wineArgs = listOf("--version"),
            timeoutMs = 15_000L,
            onLog = { wineVerOut += it; onLog(it) },
        )
        val wow64Out = mutableListOf<String>()
        DirectGlibcRuntime.runBox64WineCommand(
            context = context,
            settings = settings,
            wineArgs = listOf("C:\\windows\\system32\\cmd.exe", "/c", "echo", "WOW64_OK"),
            timeoutMs = 60_000L,
            onLog = { wow64Out += it; onLog(it) },
        )
        val wow32Out = mutableListOf<String>()
        DirectGlibcRuntime.runBox64WineCommand(
            context = context,
            settings = settings,
            wineArgs = listOf("C:\\windows\\syswow64\\cmd.exe", "/c", "echo", "WOW32_OK"),
            timeoutMs = 45_000L,
            onLog = { wow32Out += it; onLog(it) },
        )
        DirectGlibcRuntime.killWineserver(context, settings)
        val hasWine1118 = wineVerOut.any { it.contains("11.18") }
        val has64 = wow64Out.any { it.contains("WOW64_OK") }
        val has32 = wow32Out.any { it.contains("WOW32_OK") }
        val s2Ok = hasWine1118 && has64 && has32
        val wineVerLine = wineVerOut.firstOrNull {
            it.contains("wine-", ignoreCase = true) || it.contains("11.18")
        } ?: wineVerOut.firstOrNull().orEmpty()
        val s2Detail = "wine=$wineVerLine 64=$has64 32=$has32"
        stages += ProbeStageResult(2, "Wine 11.18 WoW64", s2Ok, s2Detail)
        onLog("[probe] Stage 2 (${if (s2Ok) "PASS" else "FAIL"}): $s2Detail")

        // Stage 3: Offline host filter (via LD_PRELOAD/BOX64_LD_PRELOAD hidraw_probe --dns)
        val probeBin = File(rootfs, "opt/vagwine-shims/x86_64/hidraw_probe")
        val dnsOut = mutableListOf<String>()
        val s3Rc = if (probeBin.isFile) {
            DirectGlibcRuntime.runBox64Command(
                context = context,
                settings = settings.copy(allowNet = false),
                box64Args = listOf(probeBin.absolutePath, "--dns", "update.ross-tech.com"),
                timeoutMs = 15_000L,
                onLog = { dnsOut += it; onLog(it) },
            )
        } else {
            onLog("[probe] hidraw_probe binary missing at ${probeBin.absolutePath}")
            127
        }
        val s3Ok = s3Rc == 0 && dnsOut.any { it.contains("DNS_BLOCKED") }
        val s3Detail = dnsOut.firstOrNull { it.contains("DNS_") } ?: "rc=$s3Rc"
        stages += ProbeStageResult(3, "Offline Host Filter", s3Ok, s3Detail)
        onLog("[probe] Stage 3 (${if (s3Ok) "PASS" else "FAIL"}): $s3Detail")

        // Stage 4: PE entry-page parser
        val summary = NonRootRuntimeBootstrapper.inspectNonRootInstall(context, settings)
        val appDirFile = if (summary.appDir.isNotEmpty()) File(rootfs, summary.appDir.trimStart('/')) else null
        val realRange = appDirFile?.let { DirectGlibcRuntime.resolveNoDynarecForDir(it) }
        val syntheticRange = PeHeaderParser.parseEntryPage(syntheticPe32Sample())?.box64NoDynarecArg
        val s4Ok = realRange != null || syntheticRange != null
        val s4Detail = if (realRange != null) {
            "Target entry page -> BOX64_NODYNAREC=$realRange"
        } else {
            "Parser verified (synthetic PE32 -> $syntheticRange; install app to inspect binary)"
        }
        stages += ProbeStageResult(4, "PE Entry-Page Parser", s4Ok, s4Detail)
        onLog("[probe] Stage 4 (${if (s4Ok) "PASS" else "FAIL"}): $s4Detail")

        // Stage 5: X11 display host availability
        val x11Available = x11Host.isAvailable(context)
        val xkbOk = File(rootfs, "usr/share/X11/xkb").isDirectory ||
            File(rootfs, "usr/share/xkeyboard-config-2").isDirectory
        val isEmbeddedLorie = x11Host.backendName.contains("libXlorie", ignoreCase = true)
        val s5Ok = if (isEmbeddedLorie) x11Available else x11Available && xkbOk
        val x11Sock = x11Host.expectedSocketPath(context, 0)
        val s5Detail = "${x11Host.backendName}: available=$x11Available xkb=${if (xkbOk) "OK" else "MISSING"} sock=$x11Sock"
        stages += ProbeStageResult(5, "X11 Display Host", s5Ok, s5Detail)
        onLog("[probe] Stage 5 (${if (s5Ok) "PASS" else "FAIL"}): $s5Detail")

        // Stage 6: Live USB transport + Box64 hidraw_probe gate
        val cables = androidUsb.detectCables()
        val cableSummary = if (cables.isEmpty()) "none" else cables.joinToString { "${it.vidPidHex}(${it.cableType.name})" }
        val tmpDir = File(rootfs, "tmp").apply { mkdirs() }
        val hidTestSock = File(tmpDir, "vagwine-hid-probe.sock").absolutePath
        val hidBroker = HidBrokerUsbTransport()
        val ftdi = FtdiPtyUsbTransport()
        val ftdiD2xx = FtdiD2xxBroker()
        var s6Detail = "USB=$cableSummary"
        var s6Ok = false

        try {
            val ftdiCable = cables.firstOrNull { it.cableType == CableType.FTDI_SERIAL }
            val ftdiDev = ftdiCable?.let { androidUsb.findDeviceForCable(it) }
            if (ftdiDev != null && androidUsb.hasPermission(ftdiDev)) {
                if (CableCatalog.isDirectFtdiD2xx(ftdiDev.vendorId, ftdiDev.productId)) {
                    val port = ftdiD2xx.start(context, ftdiDev, settings.diagnosticPreset, onLog)
                    val info = ftdiD2xx.descriptorInfo()
                    val ee0 = ftdiD2xx.readEepromWord(0)
                    ftdiD2xx.stop()
                    s6Detail = if (port != null && info != null) {
                        "$s6Detail | FTDI D2XX=OK (chip=${info.chipType} bcd=0x%04x ee0=%s)".format(
                            info.bcdDevice,
                            ee0?.let { "0x%04x".format(it) } ?: "none",
                        )
                    } else {
                        "$s6Detail | FTDI D2XX=FAIL"
                    }
                } else {
                    val ok = ftdi.start(context, ftdiDev, File(rootfs, settings.winePrefix.trimStart('/')).absolutePath, settings.diagnosticPreset, onLog)
                    ftdi.stop()
                    s6Detail = "$s6Detail | FTDI PTY com1=${if (ok) "OK" else "FAIL"}"
                }
            }

            // Always run Box64 hidraw_probe gate against live permitted HID or loopback HidBroker
            val hidCable = cables.firstOrNull { it.cableType == CableType.STM32_HID }
            val hidDev = hidCable?.let { androidUsb.findDeviceForCable(it) }
            val started = if (hidDev != null && androidUsb.hasPermission(hidDev)) {
                hidBroker.start(context, hidDev, hidTestSock, settings.diagnosticPreset, onLog)
            } else {
                hidBroker.startLoopbackTestServer(hidTestSock, onLog = onLog)
            }
            if (started && probeBin.isFile) {
                val hidOut = mutableListOf<String>()
                val hRc = DirectGlibcRuntime.runBox64Command(
                    context = context,
                    settings = settings,
                    box64Args = listOf(probeBin.absolutePath, "--hidraw", "/dev/hidraw0"),
                    hidSocketPath = hidTestSock,
                    timeoutMs = 15_000L,
                    onLog = { hidOut += it; onLog(it) },
                )
                val okLine = hidOut.firstOrNull { it.contains("HIDRAW_OK") }
                s6Ok = hRc == 0 && okLine != null
                s6Detail = "$s6Detail | ${okLine ?: "hidraw_probe rc=$hRc"}"
            } else {
                s6Detail = "$s6Detail | failed to start HidBroker"
            }
        } finally {
            ftdi.stop()
            ftdiD2xx.stop()
            hidBroker.stop()
        }
        stages += ProbeStageResult(6, "USB + Box64 hidraw Gate", s6Ok, s6Detail)
        onLog("[probe] Stage 6 (${if (s6Ok) "PASS" else "FAIL"}): $s6Detail")

        return stages
    }

    private fun syntheticPe32Sample(): ByteArray {
        val buf = ByteBuffer.allocate(256).order(ByteOrder.LITTLE_ENDIAN)
        buf.putShort(0, 0x5A4D.toShort())
        buf.putInt(60, 0x80)
        buf.putInt(0x80, 0x00004550)
        val opt = 0x80 + 24
        buf.putShort(opt, 0x010B.toShort())
        buf.putInt(opt + 16, 0x00007C12)
        buf.putInt(opt + 28, 0x0EA70000)
        return buf.array()
    }
}
