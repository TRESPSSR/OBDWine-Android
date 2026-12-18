package io.github.trespssr.vagwine

import io.github.trespssr.vagwine.core.WineRuntimeUtils
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WineRuntimeUtilsTest {
    @Test
    fun recognizesHelperExeVariantsAndExcludesMainOrInstallerExes() {
        assertTrue(WineRuntimeUtils.isHelperExeName("VCDSLoader.exe"))
        assertTrue(WineRuntimeUtils.isHelperExeName("VCDSLoader_X2.exe"))
        assertTrue(WineRuntimeUtils.isHelperExeName("VCDSLoader_v9.2.exe"))
        assertTrue(WineRuntimeUtils.isHelperExeName("VIIPlusLoader_08.exe"))
        assertFalse(WineRuntimeUtils.isHelperExeName("VCDS.exe"))
        assertFalse(WineRuntimeUtils.isHelperExeName("VCDS.exeL"))
        assertFalse(WineRuntimeUtils.isHelperExeName("VCDS-Release-24.5.0-Installer.exe"))
        assertFalse(WineRuntimeUtils.isHelperExeName("uninstall.exe"))
    }

    @Test
    fun resolvesSerialAndHidHelperExeVariants() {
        val root = Files.createTempDirectory("vagwine-helper-test").toFile()
        try {
            val prefixDir = File(root, "prefix")
            val appDir = File(prefixDir, "drive_c/Ross-Tech/VCDS").apply { mkdirs() }
            File(appDir, "VCDS-Release-24.5.0-Installer.exe").writeText("inst")
            File(appDir, "VCDS.exe").writeText("main")
            assertNull(WineRuntimeUtils.findSerialHelperExe(appDir))

            val loaderX2 = File(appDir, "VCDSLoader_X2.exe").apply { writeText("x2") }
            assertEquals(loaderX2.name, WineRuntimeUtils.findSerialHelperExe(appDir)?.name)

            val viiDir = File(prefixDir, "drive_c/Program Files (x86)/VIIPlusLoader").apply { mkdirs() }
            val viiVariant = File(viiDir, "VIIPlusLoader_08.exe").apply { writeText("vii") }
            assertEquals(viiVariant.name, WineRuntimeUtils.findHidHelperExe(prefixDir, appDir)?.name)

            val exact = File(appDir, "VCDSLoader.exe").apply { writeText("exact") }
            assertEquals(exact.name, WineRuntimeUtils.findSerialHelperExe(appDir)?.name)
        } finally {
            root.deleteRecursively()
        }
    }
}
