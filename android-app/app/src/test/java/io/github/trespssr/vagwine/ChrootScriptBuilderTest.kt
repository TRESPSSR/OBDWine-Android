package io.github.trespssr.vagwine

import io.github.trespssr.vagwine.core.ChrootScriptBuilder
import io.github.trespssr.vagwine.core.LaunchScriptConfig
import io.github.trespssr.vagwine.core.RootShell
import io.github.trespssr.vagwine.model.AppSettings
import io.github.trespssr.vagwine.model.LaunchMode
import io.github.trespssr.vagwine.usb.RootSysfsUsbTransport
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChrootScriptBuilderTest {
    private fun assertPosixShellValid(label: String, script: String) {
        val forbidden = listOf("local -a", "printf '%q'", "<<<", "[[ ", "flock ", "exec 9>")
        for (token in forbidden) {
            assertFalse("$label must not contain bashism '$token'", script.contains(token))
        }
        val shPath = if (File("/system/bin/sh").canExecute()) "/system/bin/sh" else "/bin/sh"
        val proc = ProcessBuilder(shPath, "-n").start()
        proc.outputStream.bufferedWriter().use { it.write(script) }
        val stderr = proc.errorStream.bufferedReader().readText()
        val rc = proc.waitFor()
        assertEquals("$label failed $shPath -n: $stderr", 0, rc)
        assertTrue("$label produced $shPath -n warnings: $stderr", stderr.isBlank())
    }

    @Test
    fun allGeneratedScriptsPassPosixSyntaxAndAvoidBashisms() {
        val settings = AppSettings(
            launchMode = LaunchMode.SERIAL_HELPER,
            geometryPreset = "1024x768",
        )
        val usbSnippet = RootSysfsUsbTransport(RootShell()).buildChrootPrepareSnippet(
            settings.normalizedRootfsPath,
            settings.winePrefix,
        )
        val scripts = mapOf(
            "usbPrepareSnippet" to usbSnippet,
            "preclean" to ChrootScriptBuilder.buildPrecleanScript(settings.normalizedRootfsPath, settings.wineDir),
            "kill" to ChrootScriptBuilder.buildKillScript(settings.normalizedRootfsPath, settings.wineDir, settings.winePrefix),
            "detect" to ChrootScriptBuilder.buildDetectVcdsFilesScript(settings.normalizedRootfsPath, settings.winePrefix),
            "launchWithGeometry" to ChrootScriptBuilder.buildLaunchScript(
                LaunchScriptConfig(
                    settings = settings,
                    effectiveMode = LaunchMode.SERIAL_HELPER,
                    x11SocketDir = "/data/local/vcds-x11/.X11-unix",
                    precomputedNoDynarec = "0xea7c000-0xea7d000",
                    usbPrepareSnippet = usbSnippet,
                ),
            ),
            "launchNoGeometryWithInstaller" to ChrootScriptBuilder.buildLaunchScript(
                LaunchScriptConfig(
                    settings = settings.copy(geometryPreset = "", safeDynarec = true, allowNet = true),
                    effectiveMode = LaunchMode.DIRECT_EXE,
                    x11SocketDir = "/data/data/com.termux/files/usr/tmp/.X11-unix",
                    installerExeHostPath = "/data/user/0/io.github.trespssr.vagwine/cache/Installer.exe",
                    ftdiBrokerPort = 43210,
                    ftdiDebug = true,
                    ftdiShimWin32HostPath = "/data/user/0/io.github.trespssr.vagwine/cache/rt-usb.dll",
                    usbPrepareSnippet = usbSnippet,
                ),
            ),
            "probe" to ChrootScriptBuilder.buildProbeScript(
                settings = settings,
                x11SocketPath = "/data/local/vcds-x11/.X11-unix/X0",
                usbPrepareSnippet = usbSnippet,
            ),
            "importTarball" to ChrootScriptBuilder.buildImportTarballScript(
                settings.normalizedRootfsPath,
                "/data/local/tmp/rootfs.tar.xz",
            ),
        )

        for ((name, script) in scripts) {
            assertPosixShellValid(name, script)
        }
    }

    @Test
    fun launchScriptIncludesCriticalWorkaroundsAndStaysIsolated() {
        val settings = AppSettings(
            launchMode = LaunchMode.SERIAL_HELPER,
            geometryPreset = "1024x768",
        )
        val usbSnippet = RootSysfsUsbTransport(RootShell()).buildChrootPrepareSnippet(
            settings.normalizedRootfsPath,
            settings.winePrefix,
        )
        val script = ChrootScriptBuilder.buildLaunchScript(
            LaunchScriptConfig(
                settings = settings,
                effectiveMode = LaunchMode.SERIAL_HELPER,
                x11SocketDir = "/data/data/com.termux/files/usr/tmp/.X11-unix",
                precomputedNoDynarec = "0xea7c000-0xea7d000",
                usbPrepareSnippet = usbSnippet,
            ),
        )

        assertTrue(script.contains("BOX64_NODYNAREC="))
        assertTrue(script.contains("0xea7c000-0xea7d000"))
        assertTrue(script.contains("BOX64_DYNAREC_CALLRET=0"))
        assertTrue(script.contains("/sys/bus/usb-serial/drivers/ftdi_sio/new_id"))
        assertTrue(script.contains("dosdevices/com1"))
        assertTrue(script.contains("vcds.exel"))
        assertTrue(script.contains("TEMP_APP_LINK"))
        assertTrue(script.contains("wineserver") && script.contains("-w"))
        assertTrue(script.contains("137"))
        assertTrue(script.contains("update.ross-tech.com"))
        // Hosts modifications must stay scoped under $ROOTFS/etc/hosts only.
        assertFalse(script.contains(" /etc/hosts"))

        val d2xxScript = ChrootScriptBuilder.buildLaunchScript(
            LaunchScriptConfig(
                settings = settings,
                effectiveMode = LaunchMode.SERIAL_HELPER,
                x11SocketDir = "/data/local/vcds-x11/.X11-unix",
                ftdiBrokerPort = 41234,
                ftdiDebug = true,
                ftdiShimWin32HostPath = "/data/user/0/io.github.trespssr.vagwine/cache/rt-usb.dll",
                usbPrepareSnippet = ":",
            ),
        )
        assertTrue(d2xxScript.contains("FTDI_BROKER_PORT=41234"))
        assertTrue(d2xxScript.contains("FTDI_DEBUG_FLAG=1"))
        assertTrue(d2xxScript.contains("VAGWINE_FTDI_PORT="))
        assertTrue(d2xxScript.contains("VAGWINE_FTDI_DEBUG="))
        assertTrue(d2xxScript.contains("vagwine-orig"))
        assertTrue(d2xxScript.contains("restore_ftdi_dll_swaps"))
    }
}
