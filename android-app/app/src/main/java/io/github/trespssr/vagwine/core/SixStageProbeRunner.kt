package io.github.trespssr.vagwine.core

import android.content.Context
import android.os.Build
import io.github.trespssr.vagwine.model.AppSettings
import io.github.trespssr.vagwine.model.CableType
import io.github.trespssr.vagwine.model.ProbeStageResult
import io.github.trespssr.vagwine.usb.AndroidUsbManagerTransport
import io.github.trespssr.vagwine.usb.FtdiD2xxBroker
import io.github.trespssr.vagwine.usb.FtdiPtyUsbTransport
import io.github.trespssr.vagwine.usb.HidBrokerProtocol
import io.github.trespssr.vagwine.usb.HidBrokerUsbTransport
import io.github.trespssr.vagwine.x11.EmbeddedX11Runtime
import io.github.trespssr.vagwine.x11.PrebuiltLorieX11Host
import io.github.trespssr.vagwine.x11.X11Host
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import java.util.Locale
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

object SixStageProbeRunner {
    suspend fun runNonRootProbe(
        context: Context,
        settings: AppSettings,
        x11Host: X11Host,
        androidUsb: AndroidUsbManagerTransport,
        onProcessStarted: ((Process) -> Unit)? = null,
        onLog: (String) -> Unit,
    ): List<ProbeStageResult> {
        val stages = mutableListOf<ProbeStageResult>()
        onLog(
            "[probe] Device: ${Build.MANUFACTURER} ${Build.MODEL}; " +
                "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}); " +
                "ABI=${Build.SUPPORTED_ABIS.joinToString()}",
        )
        val wineDir = BionicRuntimeBootstrapper.wineDir(context, settings)
        val prefixDir = BionicRuntimeBootstrapper.winePrefixDir(context, settings).apply { mkdirs() }
        val tmpDir = BionicRuntimeBootstrapper.tmpDir(context)

        // Stage 1: Native Bionic Wine 11.18 + FEXCore ARM64EC DLLs
        currentCoroutineContext().ensureActive()
        val wineVerOut = mutableListOf<String>()
        val s1Rc = BionicArm64ecEngine.runWineCommandWithDebug(
            context = context,
            settings = settings,
            wineArgs = listOf("--version"),
            timeoutMs = 15_000L,
            onProcessStarted = onProcessStarted,
            onLog = { line ->
                wineVerOut += line
                onLog(line)
            },
        )
        val hasArm64Abi = Build.SUPPORTED_ABIS.any { it.equals("arm64-v8a", ignoreCase = true) }
        val hasWine1118 = s1Rc == 0 && wineVerOut.any { it.contains("11.18") }
        val hasWowFex = BionicRuntimeBootstrapper.hasEmulatorDll(context, settings, BionicRuntimeBootstrapper.FEX_HO_DLL_32)
        val hasArm64ecFex = BionicRuntimeBootstrapper.hasEmulatorDll(context, settings, BionicRuntimeBootstrapper.FEX_HO_DLL_64)
        val has7zz = File(wineDir, "bin/7zz").let { it.isFile && it.canExecute() }
        val s1Ok = hasArm64Abi && hasWine1118 && hasWowFex && hasArm64ecFex && has7zz
        val verLine = wineVerOut.firstOrNull { it.contains("11.18") } ?: wineVerOut.firstOrNull().orEmpty()
        val s1Detail = "abi64=$hasArm64Abi wine=${verLine.ifBlank { "rc=$s1Rc" }} fex32=$hasWowFex fex64=$hasArm64ecFex 7zz=$has7zz"
        stages += ProbeStageResult(1, "Bionic Wine 11.18 + FEXCore", s1Ok, s1Detail)
        onLog("[probe] Stage 1 (${if (s1Ok) "PASS" else "FAIL"}): $s1Detail")

        // Stage 2: 64-bit & 32-bit WoW64 execution (FEXCore)
        currentCoroutineContext().ensureActive()
        BionicArm64ecEngine.killWineserver(context, settings)
        val wow64Out = mutableListOf<String>()
        val rc64 = BionicArm64ecEngine.runWineCommandWithDebug(
            context = context,
            settings = settings,
            wineArgs = listOf("C:\\windows\\system32\\cmd.exe", "/c", "echo", "WOW64_OK"),
            wineDebugOverride = "err+all,fixme-all",
            timeoutMs = 45_000L,
            onProcessStarted = onProcessStarted,
            onLog = { wow64Out += it; onLog(it) },
        )
        currentCoroutineContext().ensureActive()
        val wow32FexOut = mutableListOf<String>()
        val rc32 = BionicArm64ecEngine.runWineCommandWithDebug(
            context = context,
            settings = settings,
            wineArgs = listOf("C:\\windows\\syswow64\\cmd.exe", "/c", "echo", "FEX32_OK"),
            wineDebugOverride = "err+all,fixme-all",
            timeoutMs = 45_000L,
            onProcessStarted = onProcessStarted,
            onLog = { wow32FexOut += it; onLog(it) },
        )
        BionicArm64ecEngine.killWineserver(context, settings)
        val ok64 = rc64 == 0 && wow64Out.any { it.contains("WOW64_OK") }
        val okFex32 = rc32 == 0 && wow32FexOut.any { it.contains("FEX32_OK") }
        val s2Ok = ok64 && okFex32
        val s2Detail = "64bit=$ok64(rc=$rc64) wow64fex=$okFex32(rc=$rc32)"
        stages += ProbeStageResult(2, "ARM64EC WoW64 + FEXCore", s2Ok, s2Detail)
        onLog("[probe] Stage 2 (${if (s2Ok) "PASS" else "FAIL"}): $s2Detail")

        // Stage 3: Offline Ross-Tech DNS block inside ws2_32
        currentCoroutineContext().ensureActive()
        val dnsOut = mutableListOf<String>()
        val s3Rc = BionicArm64ecEngine.runWineCommandWithDebug(
            context = context,
            settings = settings.copy(allowNet = false),
            wineArgs = listOf("C:\\windows\\system32\\ping.exe", "-n", "1", "update.ross-tech.com"),
            wineDebugOverride = "+winsock,err+all",
            timeoutMs = 15_000L,
            onProcessStarted = onProcessStarted,
            onLog = { dnsOut += it; onLog(it) },
        )
        BionicArm64ecEngine.killWineserver(context, settings)
        val dnsBlockedTrace = dnsOut.any { it.contains("blocked update host", ignoreCase = true) }
        val dnsMissingToolOrDll = dnsOut.any {
            it.contains("command not found", ignoreCase = true) ||
                it.contains("could not load", ignoreCase = true)
        }
        val s3Ok = s3Rc != 0 && dnsBlockedTrace
        val s3Detail = when {
            dnsBlockedTrace -> "Ross-Tech host filter active (rc=$s3Rc)"
            dnsMissingToolOrDll -> "ping.exe or dependency missing (rc=$s3Rc)"
            else -> "Host filter trace missing (rc=$s3Rc)"
        }
        stages += ProbeStageResult(3, "Offline Host Filter", s3Ok, s3Detail)
        onLog("[probe] Stage 3 (${if (s3Ok) "PASS" else "FAIL"}): $s3Detail")

        // Stage 4: PE header / entry-point check
        currentCoroutineContext().ensureActive()
        val realBinary = BionicRuntimeBootstrapper.resolvePrimaryExe(context, settings)
        val realPe = realBinary?.let { PeHeaderParser.parseEntryPage(it) }
        val syntheticPe = PeHeaderParser.parseEntryPage(syntheticPe32Sample())
        val s4Ok = if (realBinary != null) realPe != null else syntheticPe != null
        val s4Detail = when {
            realBinary != null && realPe != null -> {
                val bits = if (realPe.is64Bit) "64-bit" else "32-bit"
                "${realBinary.name}: $bits entryVa=0x%x".format(Locale.US, realPe.entryVa)
            }
            realBinary != null -> {
                "${realBinary.name}: invalid or unreadable PE header"
            }
            else -> {
                val bits = if (syntheticPe?.is64Bit == true) "64-bit" else "32-bit"
                "PE parser OK (synthetic $bits entryVa=0x%x; install app to inspect binary)".format(
                    Locale.US,
                    syntheticPe?.entryVa ?: 0L,
                )
            }
        }
        stages += ProbeStageResult(4, "PE Binary Check", s4Ok, s4Detail)
        onLog("[probe] Stage 4 (${if (s4Ok) "PASS" else "FAIL"}): $s4Detail")

        // Stage 5: Embedded X11 display host availability
        currentCoroutineContext().ensureActive()
        val x11Available = x11Host.isAvailable(context)
        val xkbOk = EmbeddedX11Runtime.resolveOrExtractXkbDir(context) { onLog("[probe] $it") } != null
        val x11Sock = x11Host.expectedSocketPath(context, 0)
        var sockReady = PrebuiltLorieX11Host.isUnixSocketAlive(File(x11Sock))
        if (x11Available && !sockReady) {
            val probeSession = x11Host.startDisplay(context, 0) { onLog("[probe] $it") }
            try {
                sockReady = probeSession != null && PrebuiltLorieX11Host.isUnixSocketAlive(File(x11Sock))
            } finally {
                if (probeSession != null) {
                    x11Host.stopDisplay(context, probeSession)
                }
            }
        }
        val s5Ok = x11Available && xkbOk && sockReady
        val s5Detail = "${x11Host.backendName}: available=$x11Available xkb=${if (xkbOk) "OK" else "MISSING"} sockReady=$sockReady sock=$x11Sock"
        stages += ProbeStageResult(5, "Built-in X11 Screen", s5Ok, s5Detail)
        onLog("[probe] Stage 5 (${if (s5Ok) "PASS" else "FAIL"}): $s5Detail")

        // Stage 6: Live USB + Native Bionic winebus.so HID Gate
        currentCoroutineContext().ensureActive()
        val cables = androidUsb.detectCables()
        val cableSummary = if (cables.isEmpty()) {
            "none"
        } else {
            cables.joinToString { info ->
                val permState = androidUsb.findDeviceForCable(info)
                    ?.let { dev -> if (androidUsb.hasPermission(dev)) "OK" else "DENIED" }
                    ?: "MISSING"
                "${info.vidPidHex}(${info.cableType.name},perm=$permState)"
            }
        }
        val sa134Ok = verify134ByteSecurityAccessFrames()
        val hidTestSock = File(tmpDir, "vagwine-bionic-hid-probe.sock").absolutePath
        val hidBroker = HidBrokerUsbTransport()
        val ftdi = FtdiPtyUsbTransport()
        val ftdiD2xx = FtdiD2xxBroker(ByteArray(16).also { SecureRandom().nextBytes(it) })
        var s6Detail = "USB=$cableSummary"
        var s6Ok = false
        var ftdiPhysicalOk = false

        try {
            val ftdiCable = cables.firstOrNull { it.cableType == CableType.FTDI_SERIAL }
            val ftdiDev = ftdiCable?.let { androidUsb.findDeviceForCable(it) }
            if (ftdiDev != null && androidUsb.hasPermission(ftdiDev)) {
                if (CableCatalog.shouldUseFtdiD2xx(ftdiDev.vendorId, ftdiDev.productId, settings.ftdiBridgeMode)) {
                    val port = ftdiD2xx.start(context, ftdiDev, settings.diagnosticPreset, onLog = onLog)
                    val info = ftdiD2xx.descriptorInfo()
                    val ee0 = ftdiD2xx.readEepromWord(0)
                    ftdiD2xx.stop()
                    ftdiPhysicalOk = port != null && info != null
                    s6Detail = if (ftdiPhysicalOk && info != null) {
                        "$s6Detail | FTDI D2XX=OK (chip=${info.chipType} bcd=0x%04x ee0=%s)".format(
                            info.bcdDevice,
                            ee0?.let { "0x%04x".format(it) } ?: "none",
                        )
                    } else {
                        "$s6Detail | FTDI D2XX=FAIL"
                    }
                } else {
                    val serialProbeSock = File(tmpDir, "vagwine-bionic-serial-probe.sock").absolutePath
                    val ok = ftdi.start(
                        context = context,
                        device = ftdiDev,
                        winePrefixHostPath = prefixDir.absolutePath,
                        diagnosticPreset = settings.diagnosticPreset,
                        ctrlSockPath = serialProbeSock,
                        onLog = onLog,
                    )
                    ftdi.stop()
                    ftdiPhysicalOk = ok
                    s6Detail = "$s6Detail | FTDI PTY com1=${if (ok) "OK" else "FAIL"}"
                }
            }

            BionicArm64ecEngine.killWineserver(context, settings)
            val hidCable = cables.firstOrNull { it.cableType == CableType.STM32_HID }
            val hidDev = hidCable?.let { androidUsb.findDeviceForCable(it) }
            val physicalHid = hidDev != null && androidUsb.hasPermission(hidDev)
            val started = if (physicalHid && hidDev != null) {
                hidBroker.start(context, hidDev, hidTestSock, settings.diagnosticPreset, onLog = onLog)
            } else {
                hidBroker.startLoopbackTestServer(hidTestSock, onLog = onLog)
            }
            s6Detail += if (physicalHid) " | HID source=physical" else " | HID source=loopback (simulated)"
            if (started) {
                currentCoroutineContext().ensureActive()
                val hidOut = mutableListOf<String>()
                val hRc = BionicArm64ecEngine.runWineCommandWithDebug(
                    context = context,
                    settings = settings,
                    wineArgs = listOf("C:\\windows\\syswow64\\cmd.exe", "/c", "echo HID_OK && ping -n 2 127.0.0.1 >nul"),
                    hidSocketPath = hidTestSock,
                    wineDebugOverride = "+winebus,err+all",
                    timeoutMs = 30_000L,
                    onProcessStarted = onProcessStarted,
                    onLog = { hidOut += it; onLog(it) },
                )
                BionicArm64ecEngine.killWineserver(context, settings)
                val regLine = hidOut.firstOrNull { it.contains("Registered Android USB HID device", ignoreCase = true) }
                val winebusOk = hRc == 0 && regLine != null && sa134Ok
                s6Ok = evaluateStage6Verdict(
                    winebusOk = winebusOk,
                    ftdiDetected = ftdiCable != null,
                    ftdiPhysicalOk = ftdiPhysicalOk,
                    hidDetected = hidCable != null,
                    hidPhysicalOk = physicalHid && started,
                )
                s6Detail = if (regLine != null) {
                    "$s6Detail | sa134=$sa134Ok | $regLine"
                } else {
                    "$s6Detail | sa134=$sa134Ok | winebusrc=$hRc"
                }
            } else {
                s6Detail = "$s6Detail | failed to start HidBroker"
            }
        } finally {
            ftdi.stop()
            ftdiD2xx.stop()
            hidBroker.stop()
        }
        s6Detail += if (cables.isEmpty()) {
            " | No cable attached (simulated loopback check only)"
        } else if (s6Ok) {
            " | Physical bridge check passed; ECU communication not verified"
        } else {
            " | Physical USB or Wine bus check failed; verify permission and cable"
        }
        stages += ProbeStageResult(6, "USB + Bionic winebus Gate", s6Ok, s6Detail)
        onLog("[probe] Stage 6 (${if (s6Ok) "PASS" else "FAIL"}): $s6Detail")

        return stages
    }

    internal fun evaluateStage6Verdict(
        winebusOk: Boolean,
        ftdiDetected: Boolean,
        ftdiPhysicalOk: Boolean,
        hidDetected: Boolean,
        hidPhysicalOk: Boolean,
    ): Boolean {
        if (!winebusOk) return false
        if (!ftdiDetected && !hidDetected) return true
        if (ftdiDetected && !ftdiPhysicalOk) return false
        if (hidDetected && !hidPhysicalOk) return false
        return true
    }

    private fun verify134ByteSecurityAccessFrames(): Boolean {
        val report1 = ByteArray(64).apply { this[0] = 0x01; this[1] = 60 }
        val report2 = ByteArray(64).apply { this[0] = 0x02; this[1] = 60 }
        val report3 = ByteArray(64).apply { this[0] = 0x03; this[1] = 14 }
        val frames = listOf(report1, report2, report3).map { HidBrokerProtocol.encodeDataFrame(it) }
        val totalPayload = (report1[1].toInt() and 0xFF) + (report2[1].toInt() and 0xFF) + (report3[1].toInt() and 0xFF)
        return totalPayload == 134 && frames.all { it.size == 66 && HidBrokerProtocol.decodeDataFrameLength(it) == 64 }
    }

    private fun syntheticPe32Sample(): ByteArray {
        val buf = ByteBuffer.allocate(256).order(ByteOrder.LITTLE_ENDIAN)
        buf.putShort(0, 0x5A4D.toShort())
        buf.putInt(60, 0x80)
        buf.putInt(0x80, 0x00004550)
        buf.putShort(0x80 + 4, 0x014C.toShort())
        val opt = 0x80 + 24
        buf.putShort(opt, 0x010B.toShort())
        buf.putInt(opt + 16, 0x00007C12)
        buf.putInt(opt + 28, 0x0EA70000)
        return buf.array()
    }
}
