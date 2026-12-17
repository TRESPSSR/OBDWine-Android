package io.github.trespssr.vagwine

import io.github.trespssr.vagwine.core.BionicArm64ecEngine
import io.github.trespssr.vagwine.core.RuntimeEngineRegistry
import io.github.trespssr.vagwine.core.WineRuntimeUtils
import io.github.trespssr.vagwine.model.AppSettings
import io.github.trespssr.vagwine.model.CpuTranslator
import io.github.trespssr.vagwine.model.DiagnosticPreset
import io.github.trespssr.vagwine.model.ExecutionBackend
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Test

class BionicArm64ecEngineTest {
    private val wineDir = File("/data/user/0/io.github.trespssr.vagwine/files/wine")
    private val prefixDir = File("/data/user/0/io.github.trespssr.vagwine/files/wine-prefix")
    private val tmpDir = File("/data/user/0/io.github.trespssr.vagwine/files/wine-tmp")

    @Test
    fun `wowbox64 env sets arm64ec emulator dlls, nodynarec, hosts filter, hid socket and locale`() {
        val settings = AppSettings(
            executionBackend = ExecutionBackend.BIONIC_ARM64EC,
            cpuTranslator = CpuTranslator.WOWBOX64,
            allowNet = false,
            safeDynarec = true,
            interpreter = false,
        )
        val env = BionicArm64ecEngine.buildEnvironmentMap(
            wineDir = wineDir,
            prefixDir = prefixDir,
            tmpDir = tmpDir,
            settings = settings,
            displayNumber = 0,
            x11SocketDir = "/data/user/0/io.github.trespssr.vagwine/cache/x11/.X11-unix",
            hidSocketPath = "${tmpDir.absolutePath}/vcds-hid.sock",
            ftdiBrokerPort = 19001,
            noDynarecRange = "0xea7c000-0xea7d000",
            posixLocale = "ru_RU.UTF-8",
        )

        assertEquals("wowbox64.dll", env["HODLL"])
        assertEquals("libarm64ecfex.dll", env["HODLL64"])
        assertEquals("0xea7c000-0xea7d000", env["BOX64_NODYNAREC"])
        assertEquals("2", env["BOX64_DYNAREC_SAFEFLAGS"])
        assertEquals("2", env["BOX64_DYNAREC_STRONGMEM"])
        assertEquals("1", env["VCDS_BLOCK_ROSSTECH"])
        assertEquals("0", env["VAGWINE_ALLOW_NET"])
        assertEquals("${tmpDir.absolutePath}/vcds-hid.sock", env["VCDS_HID_SOCK"])
        assertEquals("19001", env["VAGWINE_FTDI_PORT"])
        assertEquals("unix:/data/user/0/io.github.trespssr.vagwine/cache/x11/.X11-unix/X0", env["DISPLAY"])
        assertEquals("ru_RU.UTF-8", env["VCDS_LOCALE"])
        assertEquals("ru_RU.UTF-8", env["LC_ALL"])
    }

    @Test
    fun `fexcore env selects libwow64fex, omits box64 nodynarec, and honors debug overrides`() {
        val settings = AppSettings(
            executionBackend = ExecutionBackend.BIONIC_ARM64EC,
            cpuTranslator = CpuTranslator.FEXCORE,
            allowNet = true,
            diagnosticPreset = DiagnosticPreset.LOADER_CRASH,
        )
        val env = BionicArm64ecEngine.buildEnvironmentMap(
            wineDir = wineDir,
            prefixDir = prefixDir,
            tmpDir = tmpDir,
            settings = settings,
            noDynarecRange = "0xea7c000-0xea7d000",
            wineDebugOverride = "+winsock,+winebus,err+all",
        )

        assertEquals("libwow64fex.dll", env["HODLL"])
        assertEquals("libarm64ecfex.dll", env["HODLL64"])
        assertFalse(env.containsKey("BOX64_NODYNAREC"))
        assertEquals("1", env["FEX_ENABLECODECACHINGWIP"])
        assertEquals("1", env["FEX_MULTIBLOCK"])
        assertEquals("${prefixDir.parentFile!!.absolutePath}/fex-cache", env["XDG_CACHE_HOME"])
        assertEquals("stderr", env["FEX_OUTPUTLOG"])
        assertEquals("0", env["VCDS_BLOCK_ROSSTECH"])
        assertEquals("1", env["VAGWINE_ALLOW_NET"])
        assertEquals("+winsock,+winebus,err+all", env["WINEDEBUG"])
    }

    @Test
    fun `default settings use bionic fexcore and loaders auto-override wowbox64`() {
        val defaults = AppSettings()
        assertEquals(ExecutionBackend.BIONIC_ARM64EC, defaults.executionBackend)
        assertEquals(CpuTranslator.FEXCORE, defaults.cpuTranslator)

        assertEquals(ExecutionBackend.BIONIC_ARM64EC, ExecutionBackend.fromId("bionic"))
        assertEquals(ExecutionBackend.BIONIC_ARM64EC, ExecutionBackend.fromId("glibc"))
        assertEquals(ExecutionBackend.BIONIC_ARM64EC, ExecutionBackend.fromId("proot"))
        assertEquals(ExecutionBackend.BIONIC_ARM64EC, ExecutionBackend.fromId("unknown"))
        assertSame(BionicArm64ecEngine, RuntimeEngineRegistry.forBackend(ExecutionBackend.BIONIC_ARM64EC))

        assertEquals(
            CpuTranslator.FEXCORE,
            WineRuntimeUtils.resolveEffectiveTranslator(CpuTranslator.WOWBOX64, "VCDSLoader.exe"),
        )
        assertEquals(
            CpuTranslator.FEXCORE,
            WineRuntimeUtils.resolveEffectiveTranslator(CpuTranslator.WOWBOX64, "VIIPlusLoader.exe"),
        )
        assertEquals(
            CpuTranslator.WOWBOX64,
            WineRuntimeUtils.resolveEffectiveTranslator(CpuTranslator.WOWBOX64, "VCDS.exe"),
        )
    }
}
