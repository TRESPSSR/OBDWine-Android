package io.github.trespssr.vagwine

import io.github.trespssr.vagwine.core.BionicArm64ecEngine
import io.github.trespssr.vagwine.core.RuntimeEngineRegistry
import io.github.trespssr.vagwine.model.AppSettings
import io.github.trespssr.vagwine.model.DiagnosticPreset
import io.github.trespssr.vagwine.model.WallpaperMode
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
    fun `fexcore env configures arm64ec dlls, hosts filter, hid socket, d2xx port, and locale`() {
        val settings = AppSettings(
            allowNet = false,
            diagnosticPreset = DiagnosticPreset.LOADER_CRASH,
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
            ftdiSessionTokenHex = "0123456789abcdef0123456789abcdef",
            serialCtrlSocketPath = "${tmpDir.absolutePath}/vagwine-serial-ctrl.sock",
            posixLocale = "ru_RU.UTF-8",
        )

        assertEquals("libwow64fex.dll", env["HODLL"])
        assertEquals("libarm64ecfex.dll", env["HODLL64"])
        assertFalse(env.containsKey("BOX64_NODYNAREC"))
        assertFalse(env.containsKey("FEX_ENABLECODECACHINGWIP"))
        assertEquals("0", env["FEX_HALFBARRIERTSOENABLED"])
        assertEquals("1", env["FEX_TSOENABLED"])
        assertEquals("1", env["FEX_MULTIBLOCK"])
        assertEquals("${prefixDir.parentFile!!.absolutePath}/fex-cache", env["XDG_CACHE_HOME"])
        assertEquals("stderr", env["FEX_OUTPUTLOG"])
        assertFalse(env.containsKey("FEX_SILENTLOG"))
        assertEquals("1", env["VCDS_BLOCK_ROSSTECH"])
        assertEquals("0", env["VAGWINE_ALLOW_NET"])
        assertEquals("${tmpDir.absolutePath}/vcds-hid.sock", env["VCDS_HID_SOCK"])
        assertEquals("${tmpDir.absolutePath}/vagwine-serial-ctrl.sock", env["VAGWINE_SERIAL_CTRL_SOCK"])
        assertEquals("19001", env["VAGWINE_FTDI_PORT"])
        assertEquals("0123456789abcdef0123456789abcdef", env["VAGWINE_FTDI_TOKEN"])
        assertEquals("unix:/data/user/0/io.github.trespssr.vagwine/cache/x11/.X11-unix/X0", env["DISPLAY"])
        assertEquals("ru_RU.UTF-8", env["VCDS_LOCALE"])
        assertEquals("ru_RU.UTF-8", env["LC_ALL"])

        val envWithoutSerial = BionicArm64ecEngine.buildEnvironmentMap(
            wineDir = wineDir,
            prefixDir = prefixDir,
            tmpDir = tmpDir,
            settings = settings,
        )
        assertFalse(envWithoutSerial.containsKey("VAGWINE_SERIAL_CTRL_SOCK"))

        val normalEnv = BionicArm64ecEngine.buildEnvironmentMap(
            wineDir = wineDir,
            prefixDir = prefixDir,
            tmpDir = tmpDir,
            settings = AppSettings(diagnosticPreset = DiagnosticPreset.NORMAL),
            ftdiBrokerPort = 19001,
        )
        assertEquals("0", normalEnv["FEX_HALFBARRIERTSOENABLED"])
        assertEquals("1", normalEnv["FEX_SILENTLOG"])
        assertFalse(normalEnv.containsKey("FEX_OUTPUTLOG"))
        assertEquals("-all,err+winediag,err+module,err+process,err+mscoree,err+oledb", normalEnv["WINEDEBUG"])
        assertEquals("0", normalEnv["VAGWINE_FTDI_DEBUG"])

        val usbEnv = BionicArm64ecEngine.buildEnvironmentMap(
            wineDir = wineDir,
            prefixDir = prefixDir,
            tmpDir = tmpDir,
            settings = AppSettings(diagnosticPreset = DiagnosticPreset.USB_HID_SERIAL),
            ftdiBrokerPort = 19001,
        )
        assertEquals("1", usbEnv["FEX_SILENTLOG"])
        assertEquals("1", usbEnv["VAGWINE_FTDI_DEBUG"])
    }

    @Test
    fun `default settings use fullscreen, default wallpaper, and fexcore registry`() {
        val defaults = AppSettings()
        assertEquals("", defaults.geometryPreset)
        assertEquals(WallpaperMode.DEFAULT, defaults.wallpaperMode)
        assertFalse(defaults.allowNet)
        assertSame(BionicArm64ecEngine, RuntimeEngineRegistry.forSettings(defaults))
        assertSame(BionicArm64ecEngine, RuntimeEngineRegistry.defaultEngine())
    }

    @Test
    fun `parseLaunchArgs handles flags, quotes, escaped quotes, and windows paths`() {
        assertEquals(emptyList<String>(), BionicArm64ecEngine.parseLaunchArgs(""))
        assertEquals(emptyList<String>(), BionicArm64ecEngine.parseLaunchArgs("   \t  "))
        assertEquals(listOf("/395070/VM:1"), BionicArm64ecEngine.parseLaunchArgs("/395070/VM:1"))
        assertEquals(
            listOf("/395070", "/VM:1", "-debug"),
            BionicArm64ecEngine.parseLaunchArgs("  /395070   /VM:1\t-debug "),
        )
        assertEquals(
            listOf("--cfg", "C:\\Program Files (x86)\\App\\cfg.ini", "/flag"),
            BionicArm64ecEngine.parseLaunchArgs("--cfg \"C:\\Program Files (x86)\\App\\cfg.ini\" /flag"),
        )
        assertEquals(
            listOf("say \"hi\"", "single 'quoted'"),
            BionicArm64ecEngine.parseLaunchArgs("\"say \\\"hi\\\"\" 'single '\"'quoted'\""),
        )
        assertEquals(
            listOf("a\\b\\c", "/name=Test App"),
            BionicArm64ecEngine.parseLaunchArgs("a\\b\\c '/name=Test App'"),
        )
    }

    @Test
    fun `buildTargetWineArgs handles exe, args, msi, and reg with optional virtual desktop`() {
        assertEquals(listOf("MainMenu.exe"), BionicArm64ecEngine.buildTargetWineArgs("MainMenu.exe", ""))
        assertEquals(
            listOf("Techstream.exe", "/395070/VM:1"),
            BionicArm64ecEngine.buildTargetWineArgs("Techstream.exe", "", listOf("/395070/VM:1")),
        )
        assertEquals(
            listOf("explorer", "/desktop=OBDWine,1280x720", "Techstream.exe", "/395070", "/VM:1"),
            BionicArm64ecEngine.buildTargetWineArgs("Techstream.exe", "1280x720", listOf("/395070", "/VM:1")),
        )
        assertEquals(
            listOf("msiexec", "/i", "mvci.msi"),
            BionicArm64ecEngine.buildTargetWineArgs("mvci.msi", "", listOf("/ignored")),
        )
        assertEquals(
            listOf("explorer", "/desktop=OBDWine,1024x768", "msiexec", "/i", "driver.MSI"),
            BionicArm64ecEngine.buildTargetWineArgs("driver.MSI", "1024x768", listOf("/ignored")),
        )
        assertEquals(
            listOf("regedit", "/S", "mvci-x64.reg"),
            BionicArm64ecEngine.buildTargetWineArgs("mvci-x64.reg", "", listOf("/ignored")),
        )
        assertEquals(
            listOf("regedit", "/S", "MVCI.REG"),
            BionicArm64ecEngine.buildTargetWineArgs("MVCI.REG", "1280x720", listOf("/ignored")),
        )
    }
}
