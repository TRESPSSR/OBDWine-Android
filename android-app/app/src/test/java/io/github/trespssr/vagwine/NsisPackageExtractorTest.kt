package io.github.trespssr.vagwine

import io.github.trespssr.vagwine.core.NsisPackageExtractor
import io.github.trespssr.vagwine.core.PeHeaderParser
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NsisPackageExtractorTest {
    @Test
    fun peHeaderParserReports32BitVs64Bit() {
        val pe32 = PeHeaderParser.parseEntryPage(buildSyntheticPe(magic = 0x10B, imageBase = 0x400000L, entryRva = 0x1000L))
        val pe64 = PeHeaderParser.parseEntryPage(buildSyntheticPe(magic = 0x20B, imageBase = 0x140000000L, entryRva = 0x1000L))
        assertNotNull(pe32)
        assertNotNull(pe64)
        assertFalse(pe32!!.is64Bit)
        assertTrue(pe64!!.is64Bit)
    }

    @Test
    fun detectsWin32TargetInSevenZipListing() {
        val sampleListing = """
            2023-06-05 16:40:00 .....      3089864      1234567  VCDS-32.exe
            2023-06-05 16:40:00 .....      3774912      1456789  VCDS-64.exe
            2023-06-05 16:40:00 D....            0            0  Labels
        """.trimIndent()
        val singleArchRusListing = """
            2022-04-28 12:00:00 .....      3052568      1200000  VCDS.exe
            2022-04-28 12:00:00 .....       555555       200000  Code-RUS.dat
            2022-04-28 12:00:00 .....       111111        50000  UnInstall.exe.nsis
        """.trimIndent()
        assertTrue(NsisPackageExtractor.hasWin32TargetInSevenZipListing(sampleListing))
        assertTrue(NsisPackageExtractor.hasWin32TargetInSevenZipListing(singleArchRusListing))
        assertTrue(NsisPackageExtractor.hasWin32TargetInSevenZipListing("2024-07-01 ..... 3000000 1200000 VCDS-FRM-32.exe"))
        assertTrue(NsisPackageExtractor.hasWin32TargetInSevenZipListing("2024-07-01 ..... 3000000 1200000 VCDS-DRV.exe"))
        assertTrue(NsisPackageExtractor.hasWin32TargetInSevenZipListing("2024-07-01 ..... 2000000 900000 VCDSLite.exe"))
        assertFalse(NsisPackageExtractor.hasWin32TargetInSevenZipListing("2024-07-01 ..... 3000000 1200000 VCDS-FRM-64.exe"))
        assertFalse(NsisPackageExtractor.hasWin32TargetInSevenZipListing("2024-07-01 ..... 3000000 1200000 VCDS-FRM-ARM.exe"))
        assertFalse(NsisPackageExtractor.hasWin32TargetInSevenZipListing("2024-07-01 ..... 64000000 64000000 VCDS-FRM-24.7.1-Installer.exe"))
        assertFalse(NsisPackageExtractor.hasWin32TargetInSevenZipListing("2023-06-05 ..... 1000 500 setup.exe"))
        assertFalse(NsisPackageExtractor.hasWin32TargetInSevenZipListing("2022-04-28 ..... 64000000 64000000 VCDS-RUS-22031-Installer.exe"))
        val configAnd64Listing = """
            2024-07-01 12:00:00 ..... 1200000 500000 VCDS-Config.exe
            2024-07-01 12:00:00 ..... 3800000 1500000 VCDS-64.exe
        """.trimIndent()
        assertFalse(NsisPackageExtractor.hasWin32TargetInSevenZipListing(configAnd64Listing))
    }

    @Test
    fun recognizesHelperExecutables() {
        assertTrue(NsisPackageExtractor.isHelperExecutableName("VCDSLoader.exe"))
        assertTrue(NsisPackageExtractor.isHelperExecutableName("vcdsloader.EXE"))
        assertTrue(NsisPackageExtractor.isHelperExecutableName("VIIPlusLoader.exe"))
        assertFalse(NsisPackageExtractor.isHelperExecutableName("VCDS-Release-23.3.1-Installer.exe"))
        assertFalse(NsisPackageExtractor.isHelperExecutableName("VCDS.exe"))
    }

    @Test
    fun finalizeReplaces64BitExeWith32BitAndCleansLeftovers() {
        val dir = Files.createTempDirectory("vagwine-nsis-test").toFile()
        try {
            File(dir, "VCDS.EXE").writeBytes(buildSyntheticPe(magic = 0x20B, imageBase = 0x140000000L, entryRva = 0x1000L))
            File(dir, "VCDS-32.exe").writeBytes(buildSyntheticPe(magic = 0x10B, imageBase = 0x400000L, entryRva = 0x1000L))
            File(dir, "VCDS-64.exe").writeText("64")
            File(dir, "DPInst.EXE").writeText("dp")
            File(dir, "RT-USB64.sys").writeText("sys")
            File(dir, "RT-USB.dll").writeText("dll")
            File(dir, "\$PLUGINSDIR").apply {
                mkdirs()
                File(this, "System.dll").writeText("plugin")
            }

            val logs = mutableListOf<String>()
            val ok = NsisPackageExtractor.finalizeExtractedAppDir(dir) { logs.add(it) }
            assertTrue(ok)
            val finalExe = File(dir, "VCDS.exe")
            assertTrue(finalExe.isFile)
            assertFalse(dir.listFiles()?.any { it.name == "VCDS.EXE" } == true)
            assertFalse(File(dir, "VCDS-32.exe").exists())
            assertFalse(File(dir, "VCDS-64.exe").exists())
            assertFalse(File(dir, "DPInst.EXE").exists())
            assertFalse(File(dir, "RT-USB64.sys").exists())
            assertFalse(File(dir, "\$PLUGINSDIR").exists())
            assertTrue(File(dir, "RT-USB.dll").isFile)

            val parsed = PeHeaderParser.parseEntryPage(finalExe)
            assertNotNull(parsed)
            assertFalse(parsed!!.is64Bit)
            assertEquals("VCDS.exe", finalExe.name)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun finalizeAcceptsSingleArch32BitVcdsExeClearsStaleBackupAndPreservesLoader() {
        val dir = Files.createTempDirectory("vagwine-nsis-single32").toFile()
        try {
            File(dir, "VCDS.exe").writeBytes(buildSyntheticPe(magic = 0x10B, imageBase = 0x400000L, entryRva = 0x1000L))
            File(dir, "VCDS.exeL").writeText("stale-en")
            File(dir, "VCDSLoader.exe").writeText("loader")
            File(dir, "dpinst.exe").writeText("dp")
            File(dir, "UnInstall.exe.nsis").writeText("uninst")
            File(dir, "Code-RUS.dat").writeText("rus")

            val ok = NsisPackageExtractor.finalizeExtractedAppDir(dir) {}
            assertTrue(ok)
            assertTrue(File(dir, "VCDS.exe").isFile)
            assertFalse(File(dir, "VCDS.exeL").exists())
            assertFalse(File(dir, "dpinst.exe").exists())
            assertFalse(File(dir, "UnInstall.exe.nsis").exists())
            assertTrue(File(dir, "VCDSLoader.exe").isFile)
            assertTrue(File(dir, "Code-RUS.dat").isFile)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun finalizeRejectsSingleArch64BitVcdsExe() {
        val dir = Files.createTempDirectory("vagwine-nsis-single64").toFile()
        try {
            File(dir, "VCDS.exe").writeBytes(buildSyntheticPe(magic = 0x20B, imageBase = 0x140000000L, entryRva = 0x1000L))
            assertFalse(NsisPackageExtractor.finalizeExtractedAppDir(dir) {})
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun finalizeRenamesLocalizedSplit32AndRemoves64AndArm() {
        val dir = Files.createTempDirectory("vagwine-nsis-frm32").toFile()
        try {
            File(dir, "VCDS-FRM-32.exe").writeBytes(buildSyntheticPe(magic = 0x10B, imageBase = 0x400000L, entryRva = 0x1000L))
            File(dir, "VCDS-FRM-64.exe").writeText("64")
            File(dir, "VCDS-FRM-ARM.exe").writeText("arm")
            val ok = NsisPackageExtractor.finalizeExtractedAppDir(dir) {}
            assertTrue(ok)
            assertTrue(File(dir, "VCDS-FRM.exe").isFile)
            assertFalse(File(dir, "VCDS-FRM-32.exe").exists())
            assertFalse(File(dir, "VCDS-FRM-64.exe").exists())
            assertFalse(File(dir, "VCDS-FRM-ARM.exe").exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun mergeDirectoryContentsMovesFilesPreservesProtectedUserDataAndSkipsSymlinks() {
        val root = Files.createTempDirectory("vagwine-nsis-merge").toFile()
        try {
            val src = File(root, "stage").apply { mkdirs() }
            val dst = File(root, "app").apply { mkdirs() }

            File(src, "VCDS.exe").writeText("new-exe")
            File(src, "VCDS.CFG").writeText("default-cfg")
            File(src, "Logs").apply { mkdirs() }
            File(src, "Logs/old.txt").writeText("new-log")
            val symTarget = File(root, "outside.txt").apply { writeText("secret") }
            Files.createSymbolicLink(File(src, "evil-link").toPath(), symTarget.toPath())

            File(dst, "VCDS.exe").writeText("old-exe")
            File(dst, "VCDS.CFG").writeText("user-cfg")
            File(dst, "Logs").apply { mkdirs() }
            File(dst, "Logs/old.txt").writeText("user-log")

            NsisPackageExtractor.mergeDirectoryContents(src, dst)

            assertEquals("new-exe", File(dst, "VCDS.exe").readText())
            assertFalse(File(src, "VCDS.exe").exists())
            assertEquals("user-cfg", File(dst, "VCDS.CFG").readText())
            assertEquals("user-log", File(dst, "Logs/old.txt").readText())
            assertFalse(File(dst, "evil-link").exists())
        } finally {
            root.deleteRecursively()
        }
    }

    private fun buildSyntheticPe(magic: Int, imageBase: Long, entryRva: Long): ByteArray {
        val buf = ByteArray(512)
        buf[0] = 0x4D
        buf[1] = 0x5A
        val peOff = 0x80
        writeU32(buf, 60, peOff.toLong())
        buf[peOff] = 'P'.code.toByte()
        buf[peOff + 1] = 'E'.code.toByte()
        val machine = if (magic == 0x20B) 0x8664 else 0x014C
        buf[peOff + 4] = (machine and 0xFF).toByte()
        buf[peOff + 5] = ((machine ushr 8) and 0xFF).toByte()
        val optOff = peOff + 24
        buf[optOff] = (magic and 0xFF).toByte()
        buf[optOff + 1] = ((magic ushr 8) and 0xFF).toByte()
        writeU32(buf, optOff + 16, entryRva)
        if (magic == 0x10B) {
            writeU32(buf, optOff + 28, imageBase)
        } else {
            writeU64(buf, optOff + 24, imageBase)
        }
        return buf
    }

    private fun writeU32(buf: ByteArray, off: Int, value: Long) {
        buf[off] = (value and 0xFF).toByte()
        buf[off + 1] = ((value ushr 8) and 0xFF).toByte()
        buf[off + 2] = ((value ushr 16) and 0xFF).toByte()
        buf[off + 3] = ((value ushr 24) and 0xFF).toByte()
    }

    private fun writeU64(buf: ByteArray, off: Int, value: Long) {
        writeU32(buf, off, value and 0xFFFFFFFFL)
        writeU32(buf, off + 4, (value ushr 32) and 0xFFFFFFFFL)
    }
}
