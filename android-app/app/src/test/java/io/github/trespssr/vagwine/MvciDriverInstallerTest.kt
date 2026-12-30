package io.github.trespssr.vagwine

import io.github.trespssr.vagwine.core.MvciDriverInstaller
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MvciDriverInstallerTest {
    @Test
    fun `isInstalledInPrefix requires dll and registry entry`() {
        val tmpDir = Files.createTempDirectory("vagwine-mvci-test").toFile()
        try {
            assertFalse(MvciDriverInstaller.isInstalledInPrefix(tmpDir))

            val dll = MvciDriverInstaller.driverDllFile(tmpDir).apply {
                parentFile?.mkdirs()
                writeBytes(ByteArray(8192))
            }
            assertTrue(dll.isFile)
            assertFalse(MvciDriverInstaller.isInstalledInPrefix(tmpDir))

            File(tmpDir, "system.reg").writeText(
                "[Software\\\\Wow6432Node\\\\PassThruSupport.04.04\\\\XHorse - MVCI] 123456\n",
            )
            assertTrue(MvciDriverInstaller.isInstalledInPrefix(tmpDir))
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun `buildInstallRegContent sets Wow6432Node provider and COM1 defaults`() {
        val reg = MvciDriverInstaller.buildInstallRegContent()
        assertTrue(reg.startsWith("Windows Registry Editor Version 5.00\r\n"))
        assertTrue(reg.contains("[${MvciDriverInstaller.REG_SUBKEY_WOW64}]\r\n"))
        assertTrue(reg.contains("\"FunctionLibrary\"=\"C:\\\\Program Files (x86)\\\\XHorse Electronics\\\\MVCI Driver for TOYOTA TIS\\\\MVCI32.dll\""))
        assertTrue(reg.contains("[${MvciDriverInstaller.REG_SUBKEY_WOW64}\\Parameter]\r\n"))
        assertTrue(reg.contains("\"Comport\"=dword:00000001\r\n"))
        assertTrue(reg.contains("\"USBDescription\"=\"M-VCI\"\r\n"))
        assertTrue(reg.contains("\"UseD2XX\"=dword:00000000\r\n"))

        val rm = MvciDriverInstaller.buildRemoveRegContent()
        assertTrue(rm.contains("[-${MvciDriverInstaller.REG_SUBKEY_WOW64}]\r\n"))
    }
}
