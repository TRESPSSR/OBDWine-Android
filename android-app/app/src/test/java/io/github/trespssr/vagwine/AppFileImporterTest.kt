package io.github.trespssr.vagwine

import io.github.trespssr.vagwine.core.AppFileImporter
import io.github.trespssr.vagwine.core.ArchiveKind
import io.github.trespssr.vagwine.ui.LocalPickerKind
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.Charset
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AppFileImporterTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun sanitizeFileNameAndStemPreserveUnicodeAndStripUnsafeChars() {
        val importer = AppFileImporter()
        assertEquals("Вася Диагност.exe", importer.sanitizeFileName("Вася Диагност.exe", "fallback.exe"))
        assertEquals("Diagnostic éà (v2).exe", importer.sanitizeFileName("dir/sub\\Diagnostic éà (v2).exe", "fallback.exe"))
        assertEquals("bad_name_.exe", importer.sanitizeFileName("bad:name?.exe", "fallback.exe"))
        assertEquals("clean.exe", importer.sanitizeFileName("\u0000clean.exe", "fallback.exe"))
        assertEquals("fallback.exe", importer.sanitizeFileName("...", "fallback.exe"))

        assertEquals("Вася Диагност (RUS)", importer.sanitizeDirStem("Вася Диагност (RUS).zip"))
        assertEquals("PortableApp", importer.sanitizeDirStem("..."))
        assertEquals("name_with_spaces", importer.sanitizeDirStem("  name_with_spaces.  .zip"))
    }

    @Test
    fun extractZipSafelySupportsUtf8AndCp866AndSkipsTraversal() {
        val importer = AppFileImporter()
        val root = tempFolder.newFolder("zip-test")

        val utf8Zip = File(root, "utf8.zip")
        writeZip(
            utf8Zip,
            Charsets.UTF_8,
            listOf(
                "Вася/readme.txt" to "ok",
                "../evil.exe" to "blocked",
            ),
        )
        val utf8Dest = File(root, "utf8-out").apply { mkdirs() }
        assertTrue(importer.extractZipSafely(utf8Zip, utf8Dest) {})
        assertTrue(File(utf8Dest, "Вася/readme.txt").isFile)
        assertFalse(File(root, "evil.exe").exists())

        val cp866Zip = File(root, "cp866.zip")
        writeZip(
            cp866Zip,
            Charset.forName("IBM866"),
            listOf("Вася/файл.txt" to "cp866"),
        )
        val cp866Dest = File(root, "cp866-out").apply { mkdirs() }
        assertTrue(importer.extractZipSafely(cp866Zip, cp866Dest) {})
        assertTrue(File(cp866Dest, "Вася/файл.txt").isFile)
        assertEquals("cp866", File(cp866Dest, "Вася/файл.txt").readText(Charsets.UTF_8))

        val cp1251Zip = File(root, "cp1251.zip")
        writeZip(
            cp1251Zip,
            Charset.forName("windows-1251"),
            listOf("Вася/файл.txt" to "cp1251"),
        )
        val cp1251Dest = File(root, "cp1251-out").apply { mkdirs() }
        assertTrue(importer.extractZipSafely(cp1251Zip, cp1251Dest) {})
        val cp1251Files = cp1251Dest.walkTopDown().filter { it.isFile }.map { it.relativeTo(cp1251Dest).path }.toList()
        assertTrue("Expected Вася/файл.txt but found $cp1251Files", File(cp1251Dest, "Вася/файл.txt").isFile)
        assertEquals("cp1251", File(cp1251Dest, "Вася/файл.txt").readText(Charsets.UTF_8))
    }

    @Test
    fun findPrimaryAppRootDirRanksByPrimaryExeRankAndPrefersShallowerDepth() {
        val importer = AppFileImporter()
        val pe32 = buildMinimalPe32Bytes()
        val extractRoot = tempFolder.newFolder("extract-root")

        // Mixed archive: helper in root + primary app in Ross-Tech/VCDS and lower-ranked tool in tools/
        File(extractRoot, "VCDSLoader.exe").writeBytes(pe32)
        val toolsDir = File(extractRoot, "tools").apply { mkdirs() }
        File(toolsDir, "GenericTool.exe").writeBytes(pe32)
        val rossDir = File(extractRoot, "Ross-Tech/VCDS").apply { mkdirs() }
        File(rossDir, "VCDS.exe").writeBytes(pe32)

        assertEquals(rossDir.canonicalPath, importer.findPrimaryAppRootDir(extractRoot)?.canonicalPath)

        // Equal rank: shallower extractRoot (depth 0) beats nested directory (depth 1).
        val shallowRoot = tempFolder.newFolder("shallow-root")
        File(shallowRoot, "FORScan.exe").writeBytes(pe32)
        val nestedDir = File(shallowRoot, "sub").apply { mkdirs() }
        File(nestedDir, "FORScan.exe").writeBytes(pe32)

        assertEquals(shallowRoot.canonicalPath, importer.findPrimaryAppRootDir(shallowRoot)?.canonicalPath)
    }

    @Test
    fun detectArchiveKindUsesMagicBytesAndExtensionSafely() {
        val importer = AppFileImporter()
        val dir = tempFolder.newFolder("magic-test")

        val extlessZip = File(dir, "bundle")
        writeZip(extlessZip, Charsets.UTF_8, listOf("app.txt" to "hi"))
        assertEquals(ArchiveKind.ZIP, importer.detectArchiveKind(extlessZip, extlessZip.name))

        val sevenZip = File(dir, "archive.7zip")
        sevenZip.writeBytes(byteArrayOf(0x37, 0x7A, 0xBC.toByte(), 0xAF.toByte(), 0x27, 0x1C, 0x00, 0x04))
        assertEquals(ArchiveKind.SEVEN_ZIP, importer.detectArchiveKind(sevenZip, sevenZip.name))

        val extless7z = File(dir, "packed")
        extless7z.writeBytes(byteArrayOf(0x37, 0x7A, 0xBC.toByte(), 0xAF.toByte(), 0x27, 0x1C, 0x00, 0x04))
        assertEquals(ArchiveKind.SEVEN_ZIP, importer.detectArchiveKind(extless7z, extless7z.name))

        val peNamed7z = File(dir, "fake.7z")
        peNamed7z.writeBytes(buildMinimalPe32Bytes())
        assertEquals(null, importer.detectArchiveKind(peNamed7z, peNamed7z.name))

        val peNamedZip = File(dir, "fake.zip")
        peNamedZip.writeBytes(buildMinimalPe32Bytes())
        assertEquals(null, importer.detectArchiveKind(peNamedZip, peNamedZip.name))

        val msiFile = File(dir, "setup.msi")
        msiFile.writeBytes(byteArrayOf(0xD0.toByte(), 0xCF.toByte(), 0x11, 0xE0.toByte(), 0x00, 0x00))
        assertEquals(null, importer.detectArchiveKind(msiFile, msiFile.name))
    }

    @Test
    fun findInstallerInExtractedDirPrefersSetupAndShallowerDepth() {
        val importer = AppFileImporter()
        val pe32 = buildMinimalPe32Bytes()
        val extractRoot = tempFolder.newFolder("installer-extract")

        File(extractRoot, "unins000.exe").writeBytes(pe32)
        File(extractRoot, "DPInst.exe").writeBytes(pe32)
        val nested = File(extractRoot, "nested").apply { mkdirs() }
        File(nested, "FORScanSetup.exe").writeBytes(pe32)
        val rootSetup = File(extractRoot, "FORScanSetup.exe")
        rootSetup.writeBytes(pe32)
        assertEquals(rootSetup.canonicalPath, importer.findInstallerInExtractedDir(extractRoot)?.canonicalPath)

        val msiRoot = tempFolder.newFolder("msi-extract")
        val msi = File(msiRoot, "driver.msi")
        msi.writeBytes(byteArrayOf(0xD0.toByte(), 0xCF.toByte(), 0x11, 0xE0.toByte()))
        File(msiRoot, "readme.exe").writeBytes(pe32)
        assertEquals(msi.canonicalPath, importer.findInstallerInExtractedDir(msiRoot)?.canonicalPath)
    }

    @Test
    fun standaloneInstallExeArchiveIsDeferredToInstallerDetection() {
        val importer = AppFileImporter()
        val pe32 = buildMinimalPe32Bytes()

        val standaloneRoot = tempFolder.newFolder("standalone-install")
        val installExe = File(standaloneRoot, "MyTool-Install.exe")
        installExe.writeBytes(pe32)
        File(standaloneRoot, "readme.txt").writeText("install me")
        assertNull(importer.findPrimaryAppRootDir(standaloneRoot))
        assertEquals(installExe.canonicalPath, importer.findInstallerInExtractedDir(standaloneRoot)?.canonicalPath)

        val portableWithDllRoot = tempFolder.newFolder("portable-install-with-dll")
        File(portableWithDllRoot, "Install_App.exe").writeBytes(pe32)
        File(portableWithDllRoot, "runtime.dll").writeBytes(byteArrayOf(0x4D, 0x5A))
        assertEquals(portableWithDllRoot.canonicalPath, importer.findPrimaryAppRootDir(portableWithDllRoot)?.canonicalPath)

        val portableWithSiblingExeRoot = tempFolder.newFolder("portable-install-with-exe")
        File(portableWithSiblingExeRoot, "Install_Helper.exe").writeBytes(pe32)
        File(portableWithSiblingExeRoot, "MyTool.exe").writeBytes(pe32)
        assertEquals(portableWithSiblingExeRoot.canonicalPath, importer.findPrimaryAppRootDir(portableWithSiblingExeRoot)?.canonicalPath)
    }

    @Test
    fun parse7zSltListingValidatesPathsSymlinksAndLimits() {
        val importer = AppFileImporter()

        val valid = listOf(
            "7-Zip (z) 24.09 (arm64)",
            "--",
            "Path = /data/local/tmp/bundle.7z",
            "Type = 7z",
            "",
            "----------",
            "Path = Ross-Tech\\VCDS",
            "Folder = +",
            "Size = 0",
            "Attributes = D",
            "",
            "Path = Ross-Tech\\VCDS\\VCDS.exe",
            "Size = 1024",
            "Attributes = A_ -rwxr-xr-x",
            "",
            "Path = Ross-Tech\\VCDS\\empty.cfg",
            "Size = 0",
            "Attributes = A",
        )
        assertEquals(
            AppFileImporter.SevenZipListingResult.Valid(entries = 3, totalBytes = 1024L),
            importer.parse7zSltListing(valid),
        )

        val traversal = listOf(
            "----------",
            "Path = Ross-Tech\\..\\..\\evil.exe",
            "Size = 16",
            "Attributes = A",
        )
        assertTrue(importer.parse7zSltListing(traversal) is AppFileImporter.SevenZipListingResult.Rejected)

        val absolutePath = listOf(
            "----------",
            "Path = /etc/passwd",
            "Size = 16",
            "Attributes = A",
        )
        assertTrue(importer.parse7zSltListing(absolutePath) is AppFileImporter.SevenZipListingResult.Rejected)

        val driveLetter = listOf(
            "----------",
            "Path = C:\\Windows\\evil.dll",
            "Size = 16",
            "Attributes = A",
        )
        assertTrue(importer.parse7zSltListing(driveLetter) is AppFileImporter.SevenZipListingResult.Rejected)

        val symlinkField = listOf(
            "----------",
            "Path = app/link",
            "Size = 10",
            "Attributes = L_ lrwxrwxrwx",
            "Symbolic Link = ../secret",
        )
        assertTrue(importer.parse7zSltListing(symlinkField) is AppFileImporter.SevenZipListingResult.Rejected)

        val symlinkAttrOnly = listOf(
            "----------",
            "Path = app/winlink",
            "Size = 0",
            "Attributes = L",
        )
        assertTrue(importer.parse7zSltListing(symlinkAttrOnly) is AppFileImporter.SevenZipListingResult.Rejected)

        val symlinkLongWinAttrs = listOf(
            "----------",
            "Path = app/winreparse",
            "Size = 0",
            "Attributes = D.HSA.L",
        )
        assertTrue(importer.parse7zSltListing(symlinkLongWinAttrs) is AppFileImporter.SevenZipListingResult.Rejected)

        val oversize = listOf(
            "----------",
            "Path = huge.bin",
            "Size = ${2L * 1024L * 1024L * 1024L + 1L}",
            "Attributes = A",
        )
        assertTrue(importer.parse7zSltListing(oversize) is AppFileImporter.SevenZipListingResult.Rejected)

        val tooManyEntries = listOf(
            "----------",
            "Path = a.txt",
            "Size = 1",
            "",
            "Path = b.txt",
            "Size = 1",
        )
        assertTrue(
            importer.parse7zSltListing(tooManyEntries, maxEntries = 1) is AppFileImporter.SevenZipListingResult.Rejected,
        )

        val missingSeparator = listOf(
            "Listing archive: broken.7z",
            "Path = broken.7z",
        )
        assertTrue(importer.parse7zSltListing(missingSeparator) is AppFileImporter.SevenZipListingResult.Rejected)

        val errorLine = listOf(
            "ERROR: Can not open archive",
            "----------",
            "Path = a.txt",
            "Size = 1",
        )
        assertTrue(importer.parse7zSltListing(errorLine) is AppFileImporter.SevenZipListingResult.Rejected)
    }

    @Test
    fun installerPickersAcceptZipAnd7zArchives() {
        val expected = setOf("exe", "msi", "zip", "7z")
        assertEquals(expected, LocalPickerKind.INSTALLER_EXE.extensions)
        assertEquals(expected, LocalPickerKind.EXTRA_INSTALLER.extensions)
    }

    private fun writeZip(target: File, charset: Charset, entries: List<Pair<String, String>>) {
        ZipOutputStream(FileOutputStream(target), charset).use { zos ->
            for ((name, content) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(content.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
        }
    }

    private fun buildMinimalPe32Bytes(): ByteArray {
        val buf = ByteArray(512)
        buf[0] = 0x4D
        buf[1] = 0x5A
        val peOff = 0x80
        buf[60] = (peOff and 0xFF).toByte()
        buf[peOff] = 'P'.code.toByte()
        buf[peOff + 1] = 'E'.code.toByte()
        buf[peOff + 4] = 0x4C
        buf[peOff + 5] = 0x01
        val optOff = peOff + 24
        buf[optOff] = 0x0B
        buf[optOff + 1] = 0x01
        buf[optOff + 16] = 0x00
        buf[optOff + 17] = 0x10
        buf[optOff + 30] = 0x40
        return buf
    }
}
