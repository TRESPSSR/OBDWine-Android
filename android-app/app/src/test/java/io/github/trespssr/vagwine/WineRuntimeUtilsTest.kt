package io.github.trespssr.vagwine

import io.github.trespssr.vagwine.core.WineRuntimeUtils
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WineRuntimeUtilsTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun recognizesHelperExeVariantsAndExcludesMainOrInstallerExes() {
        assertTrue(WineRuntimeUtils.isHelperExeName("VCDSLoader.exe"))
        assertTrue(WineRuntimeUtils.isHelperExeName("vcdsloader_v9.2.EXE"))
        assertTrue(WineRuntimeUtils.isHelperExeName("vcds-loader.exe"))
        assertTrue(WineRuntimeUtils.isHelperExeName("rt-loader.exe"))
        assertTrue(WineRuntimeUtils.isHelperExeName("VIIPlusLoader-08.024.06.exe"))
        assertFalse(WineRuntimeUtils.isHelperExeName("Loader.exe"))
        assertFalse(WineRuntimeUtils.isHelperExeName("ForscanLoader.exe"))
        assertFalse(WineRuntimeUtils.isHelperExeName("VCDSLoader-Full.exe"))

        assertFalse(WineRuntimeUtils.isHelperExeName("VCDS.exe"))
        assertFalse(WineRuntimeUtils.isHelperExeName("VCDS-RUS.exe"))
        assertFalse(WineRuntimeUtils.isHelperExeName("VCDS-Release-23.3.1-Installer.exe"))
        assertFalse(WineRuntimeUtils.isHelperExeName("uninst.exe"))
    }

    @Test
    fun resolvesSerialAndHidHelperExeVariants() {
        val root = tempFolder.newFolder("resolve-helper")
        val prefix = File(root, "prefix")
        val appDir = File(prefix, "drive_c/Ross-Tech/VCDS").apply { mkdirs() }

        val loader = File(appDir, "VCDSLoader_23.exe").apply { writeText("loader") }
        val hidHelper = File(appDir, "VIIPlusLoader_2025.exe").apply { writeText("vii") }

        assertEquals(loader.absolutePath, WineRuntimeUtils.findSerialHelperExe(appDir)?.absolutePath)
        assertEquals(hidHelper.absolutePath, WineRuntimeUtils.findHidHelperExe(prefix, appDir)?.absolutePath)

        val unrelatedDir = tempFolder.newFolder("empty-dir")
        assertNull(WineRuntimeUtils.findSerialHelperExe(unrelatedDir))
    }

    @Test
    fun writeBytesAtomicallyIfChangedPreservesOpenFileAndSkipsIdentical() {
        val dir = tempFolder.newFolder("atomic-write")
        val target = File(dir, "sample.dll")
        val initial = byteArrayOf(1, 2, 3, 4)

        assertTrue(WineRuntimeUtils.writeBytesAtomicallyIfChanged(target, initial, executable = true))
        assertArrayEquals(initial, target.readBytes())
        assertTrue(target.canExecute())

        assertFalse(WineRuntimeUtils.writeBytesAtomicallyIfChanged(target, initial, executable = true))

        val updated = byteArrayOf(5, 6, 7, 8, 9)
        assertTrue(WineRuntimeUtils.writeBytesAtomicallyIfChanged(target, updated, executable = false))
        assertArrayEquals(updated, target.readBytes())

        val ephemeral = File(dir, "shim.dll")
        assertTrue(WineRuntimeUtils.writeBytesAtomicallyIfChanged(ephemeral, initial, executable = true, sync = false))
        assertArrayEquals(initial, ephemeral.readBytes())
        assertFalse(WineRuntimeUtils.writeBytesAtomicallyIfChanged(ephemeral, initial, executable = true, sync = false))
    }

    @Test
    fun executeProcessCapturesOutputAndEnforcesTimeout() {
        val out = mutableListOf<String>()
        val okRc = WineRuntimeUtils.executeProcess(
            pb = ProcessBuilder("sh", "-c", "echo hello; echo err >&2"),
            timeoutMs = 5_000L,
            onLog = { out += it },
        )
        assertEquals(0, okRc)
        assertTrue(out.contains("hello"))
        assertTrue(out.contains("err"))

        val timeoutRc = WineRuntimeUtils.executeProcess(
            pb = ProcessBuilder("sh", "-c", "sleep 5"),
            timeoutMs = 150L,
            onLog = {},
        )
        assertEquals(124, timeoutRc)
    }

    @Test
    fun isWinePrefixReadyRequiresFullSystemRegAndKernel32() {
        val prefix = tempFolder.newFolder("wine-prefix")
        assertFalse(WineRuntimeUtils.isWinePrefixReady(prefix))

        val systemReg = File(prefix, "system.reg")
        systemReg.writeText("short")
        val k32 = File(prefix, "drive_c/windows/system32/kernel32.dll").apply {
            parentFile?.mkdirs()
            writeText("pe64")
        }
        val wowK32 = File(prefix, "drive_c/windows/syswow64/kernel32.dll").apply {
            parentFile?.mkdirs()
            writeText("pe32")
        }
        assertFalse(WineRuntimeUtils.isWinePrefixReady(prefix))

        systemReg.writeText("x".repeat(4096))
        assertTrue(k32.isFile && wowK32.isFile)
        assertTrue(WineRuntimeUtils.isWinePrefixReady(prefix))
    }

    @Test
    fun ensureDosDevicesLinksCreatesAndKeepsDriveSymlinksIdempotently() {
        val prefix = tempFolder.newFolder("dosdevices-prefix")
        WineRuntimeUtils.ensureDosDevicesLinks(prefix)

        val driveC = File(prefix, "dosdevices/c:").toPath()
        val driveZ = File(prefix, "dosdevices/z:").toPath()
        assertTrue(Files.isSymbolicLink(driveC))
        assertTrue(Files.isSymbolicLink(driveZ))
        assertEquals("../drive_c", Files.readSymbolicLink(driveC).toString())
        assertEquals("/", Files.readSymbolicLink(driveZ).toString())

        WineRuntimeUtils.ensureDosDevicesLinks(prefix)
        assertEquals("../drive_c", Files.readSymbolicLink(driveC).toString())
        assertEquals("/", Files.readSymbolicLink(driveZ).toString())
    }

    @Test
    fun extractTarArchiveHandlesFilesSymlinksAndHardlinksSafely() {
        val srcArchive = tempFolder.newFile("sample.tar.gz")
        val destDir = tempFolder.newFolder("extract-safe")

        FileOutputStream(srcArchive).use { fos ->
            GzipCompressorOutputStream(fos).use { gz ->
                TarArchiveOutputStream(gz).use { tos ->
                    val payload = "hello-wine".toByteArray()
                    val fileEntry = TarArchiveEntry("bin/tool.sh").apply { size = payload.size.toLong() }
                    tos.putArchiveEntry(fileEntry)
                    tos.write(payload)
                    tos.closeArchiveEntry()

                    val symEntry = TarArchiveEntry("bin/tool-sym", TarArchiveEntry.LF_SYMLINK).apply {
                        linkName = "tool.sh"
                    }
                    tos.putArchiveEntry(symEntry)
                    tos.closeArchiveEntry()

                    val hardEntry = TarArchiveEntry("bin/tool-hard", TarArchiveEntry.LF_LINK).apply {
                        linkName = "bin/tool.sh"
                    }
                    tos.putArchiveEntry(hardEntry)
                    tos.closeArchiveEntry()
                }
            }
        }

        WineRuntimeUtils.extractTarArchive(srcArchive, destDir)

        val extracted = File(destDir, "bin/tool.sh")
        assertTrue(extracted.isFile)
        assertEquals("hello-wine", extracted.readText())
        assertTrue(Files.isSymbolicLink(File(destDir, "bin/tool-sym").toPath()))
        assertEquals("hello-wine", File(destDir, "bin/tool-hard").readText())
    }

    @Test
    fun extractTarInputStreamRejectsTraversalAndEscapingSymlinks() {
        val destA = tempFolder.newFolder("extract-traversal")
        val traversalTar = buildTarBytes { tos ->
            val data = "bad".toByteArray()
            val entry = TarArchiveEntry("../escape.txt").apply { size = data.size.toLong() }
            tos.putArchiveEntry(entry)
            tos.write(data)
            tos.closeArchiveEntry()
        }
        try {
            WineRuntimeUtils.extractTarInputStream(ByteArrayInputStream(traversalTar), "evil.tar", destA)
            fail("Expected SecurityException for ../ traversal")
        } catch (_: SecurityException) {
            // expected
        }

        val destB = tempFolder.newFolder("extract-sym-escape")
        val symEscapeTar = buildTarBytes { tos ->
            val entry = TarArchiveEntry("sub/link", TarArchiveEntry.LF_SYMLINK).apply {
                linkName = "../../outside"
            }
            tos.putArchiveEntry(entry)
            tos.closeArchiveEntry()
        }
        try {
            WineRuntimeUtils.extractTarInputStream(ByteArrayInputStream(symEscapeTar), "evil-sym.tar", destB)
            fail("Expected SecurityException for escaping symlink")
        } catch (_: SecurityException) {
            // expected
        }
    }

    @Test
    fun isWineProcessCmdlineMatchesOnlyWineProcessesAndNeverAppZygote() {
        val wineDir = "/data/user/0/io.github.trespssr.vagwine/files/bionic-wine"
        val prefix = "/data/user/0/io.github.trespssr.vagwine/files/wine-prefix"

        assertTrue(
            WineRuntimeUtils.isWineProcessCmdline(
                cmdline = "$wineDir/bin/wine VCDS.exe",
                exePath = "$wineDir/bin/wine",
                wineDirPath = wineDir,
                prefixDirPath = prefix,
            ),
        )
        assertTrue(
            WineRuntimeUtils.isWineProcessCmdline(
                cmdline = "C:\\Ross-Tech\\VCDS\\VCDS.exe $prefix",
                exePath = "/system/bin/app_process64",
                wineDirPath = wineDir,
                prefixDirPath = prefix,
            ),
        )
        assertFalse(
            WineRuntimeUtils.isWineProcessCmdline(
                cmdline = "io.github.trespssr.vagwine:x11",
                exePath = "/system/bin/app_process64",
                wineDirPath = wineDir,
                prefixDirPath = prefix,
            ),
        )
    }

    @Test
    fun deduplicatePrefixDllsReplacesIdenticalDllsWithSymlinksAndPreservesModifiedFiles() {
        val root = tempFolder.newFolder("dedup")
        val wineDir = File(root, "wine")
        val prefixDir = File(root, "prefix")

        val peDir32 = File(wineDir, "lib/wine/i386-windows").apply { mkdirs() }
        val syswow = File(prefixDir, "drive_c/windows/syswow64").apply { mkdirs() }

        val sharedBytes = ByteArray(128) { (it and 0xFF).toByte() }
        File(peDir32, "same.dll").writeBytes(sharedBytes)
        File(syswow, "same.dll").writeBytes(sharedBytes)

        File(peDir32, "modified.dll").writeBytes(byteArrayOf(1, 2, 3))
        File(syswow, "modified.dll").writeBytes(byteArrayOf(9, 8, 7))

        val stats = WineRuntimeUtils.deduplicatePrefixDlls(wineDir, prefixDir) {}
        assertEquals(1, stats.linkedFiles)
        assertTrue(stats.bytesSaved >= 128L)
        assertTrue(Files.isSymbolicLink(File(syswow, "same.dll").toPath()))
        assertFalse(Files.isSymbolicLink(File(syswow, "modified.dll").toPath()))
    }

    @Test
    fun extractTarArchiveDetectsGzipByMagicBytesAndOverwritesDanglingSymlinkSafely() {
        val archive = tempFolder.newFile("magic.bin")
        val destDir = tempFolder.newFolder("extract-dangling")
        File(destDir, "file.txt").apply {
            val linkTarget = File(destDir, "missing-target")
            Files.createSymbolicLink(toPath(), linkTarget.toPath())
        }

        FileOutputStream(archive).use { fos ->
            GzipCompressorOutputStream(fos).use { gz ->
                TarArchiveOutputStream(gz).use { tos ->
                    val data = "fresh-content".toByteArray()
                    val entry = TarArchiveEntry("file.txt").apply { size = data.size.toLong() }
                    tos.putArchiveEntry(entry)
                    tos.write(data)
                    tos.closeArchiveEntry()
                }
            }
        }

        WineRuntimeUtils.extractTarArchive(archive, destDir)
        val out = File(destDir, "file.txt")
        assertFalse(Files.isSymbolicLink(out.toPath()))
        assertEquals("fresh-content", out.readText())
    }

    @Test
    fun stageAndRestoreFtdiDllOverrideHandlesOriginalBackupsAndMarkers() {
        val root = tempFolder.newFolder("ftdi-stage")
        val appDir = File(root, "app").apply { mkdirs() }
        val shim = File(root, "shim.dll").apply { writeBytes("SHIM_DLL".toByteArray()) }
        val original = File(appDir, "rt-usb.dll").apply { writeBytes("GENUINE_DLL".toByteArray()) }

        val backups = mutableListOf<Pair<File, File>>()
        WineRuntimeUtils.stageFtdiDllOverride(appDir, shim, "rt-usb.dll", backups, onLog = {})
        assertEquals("SHIM_DLL", original.readText())
        assertEquals("GENUINE_DLL", File(appDir, "rt-usb.dll.vagwine-orig").readText())
        assertTrue(File(appDir, "rt-usb.dll.vagwine-staged").isFile)
        assertNotEquals("GENUINE_DLL", original.readText())

        WineRuntimeUtils.restoreOrphanedFtdiBackups(appDir, onLog = {})
        assertEquals("GENUINE_DLL", original.readText())
        assertFalse(File(appDir, "rt-usb.dll.vagwine-orig").exists())
        assertFalse(File(appDir, "rt-usb.dll.vagwine-staged").exists())

        // Also verify orphaned staged shim without original is deleted, and marker cleanup works
        val orphanDll = File(appDir, "rtus64.dll").apply { writeText("ORPHAN_SHIM") }
        val orphanMarker = File(appDir, "rtus64.dll.vagwine-staged").apply { writeText("1") }
        WineRuntimeUtils.restoreOrphanedFtdiBackups(appDir, onLog = {})
        assertFalse(orphanDll.exists())
        assertFalse(orphanMarker.exists())

        val leftoverMarker = File(appDir, "leftover.dll.vagwine-staged").apply { writeText("1") }
        WineRuntimeUtils.clearFtdiBackupMarkers(appDir)
        assertFalse(leftoverMarker.exists())
    }

    @Test
    fun cleanInstalledAppFilesPreservesUserDataAndOptionalHelpers() {
        val appDir = tempFolder.newFolder("vcds-app")
        File(appDir, "VCDS.exe").writeBytes(ByteArray(128))
        File(appDir, "VCDS.exeL").writeBytes(ByteArray(128))
        File(appDir, "VCDS-RUS-Installer.exe").writeBytes(ByteArray(256))
        File(appDir, "VCDSLoader.exe").writeBytes(ByteArray(64))
        File(appDir, "VIIPlusLoader/vii.bin").apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(32))
        }
        File(appDir, "VCDS.CFG").writeText("cfg=1")
        File(appDir, "MyAutoScan.txt").writeText("scan=1")
        File(appDir, "Logs/log1.txt").apply {
            parentFile?.mkdirs()
            writeText("log")
        }
        File(appDir, "Debug/dbg1.txt").apply {
            parentFile?.mkdirs()
            writeText("dbg")
        }
        File(appDir, "Scans/scan1.txt").apply {
            parentFile?.mkdirs()
            writeText("scan")
        }
        File(appDir, "Labels/stock.clb").apply {
            parentFile?.mkdirs()
            writeText("stock")
        }
        File(appDir, "Labels/User/custom.lbl").apply {
            parentFile?.mkdirs()
            writeText("user")
        }
        File(appDir, ".vagwine-nsis-stage/keep.tmp").apply {
            parentFile?.mkdirs()
            writeText("stage")
        }

        // Reinstall mode: keep helpers and excluded stage dir.
        val prunedBytes = WineRuntimeUtils.cleanInstalledAppFiles(
            appDir = appDir,
            keepHelpers = true,
            onLog = {},
            excludeNames = setOf(".vagwine-nsis-stage"),
        )
        assertTrue(prunedBytes >= 512L)
        assertFalse(File(appDir, "VCDS.exe").exists())
        assertFalse(File(appDir, "VCDS.exeL").exists())
        assertFalse(File(appDir, "VCDS-RUS-Installer.exe").exists())
        assertFalse(File(appDir, "Labels/stock.clb").exists())
        assertTrue(File(appDir, "VCDSLoader.exe").isFile)
        assertTrue(File(appDir, "VIIPlusLoader/vii.bin").isFile)
        assertTrue(File(appDir, ".vagwine-nsis-stage/keep.tmp").isFile)
        assertTrue(File(appDir, "Labels/User/custom.lbl").isFile)
        assertTrue(File(appDir, "VCDS.CFG").isFile)
        assertTrue(File(appDir, "MyAutoScan.txt").isFile)
        assertTrue(File(appDir, "Logs/log1.txt").isFile)
        assertTrue(File(appDir, "Debug/dbg1.txt").isFile)
        assertTrue(File(appDir, "Scans/scan1.txt").isFile)

        // Full reset mode: also remove helpers while preserving user data.
        File(appDir, "VCDS.exe").writeBytes(ByteArray(64))
        File(appDir, "Labels/other.lbl").writeText("other")
        val resetBytes = WineRuntimeUtils.cleanInstalledAppFiles(
            appDir = appDir,
            keepHelpers = false,
            onLog = {},
        )
        assertTrue(resetBytes >= 160L)
        assertFalse(File(appDir, "VCDS.exe").exists())
        assertFalse(File(appDir, "VCDSLoader.exe").exists())
        assertFalse(File(appDir, "VIIPlusLoader").exists())
        assertFalse(File(appDir, "Labels/other.lbl").exists())
        assertTrue(File(appDir, "Labels/User/custom.lbl").isFile)
        assertTrue(File(appDir, "VCDS.CFG").isFile)
        assertTrue(File(appDir, "MyAutoScan.txt").isFile)
        assertTrue(File(appDir, "Logs/log1.txt").isFile)
        assertTrue(File(appDir, "Debug/dbg1.txt").isFile)
        assertTrue(File(appDir, "Scans/scan1.txt").isFile)
    }

    @Test
    fun discoversAndRanksLocalizedAndGenericDiagnosticApps() {
        val prefix = tempFolder.newFolder("discover-prefix")
        val pe32 = buildMinimalPe32Bytes()
        fun writeExe(rel: String): File = File(prefix, rel).apply {
            parentFile?.mkdirs()
            writeBytes(pe32)
        }

        val vcdsFrm = writeExe("drive_c/Ross-Tech/VCDS-FRM/VCDS-FRM.exe")
        val vasyaMain = writeExe("drive_c/ВАСЯ диагност/Вася Диагност.exe")
        val vasyaVd = writeExe("drive_c/ВАСЯ диагност/VD.exe")
        val forscan = writeExe("drive_c/Apps/FORScan/FORScan.exe")
        val vagcom = writeExe("drive_c/Program Files/VAG-COM/VagCom.exe")

        // Excluded system, sub-utility, redistributable, and helper binaries
        writeExe("drive_c/windows/explorer.exe")
        writeExe("drive_c/Ross-Tech/VCDS-FRM/VCScope.exe")
        writeExe("drive_c/Ross-Tech/VCDS-FRM/LCode.exe")
        writeExe("drive_c/Ross-Tech/VCDS-FRM/unins000.exe")
        writeExe("drive_c/Ross-Tech/VCDS-FRM/vcredist_x86.exe")
        writeExe("drive_c/Ross-Tech/VCDS-FRM/VCDSLoader.exe")

        assertEquals(vcdsFrm.absolutePath, WineRuntimeUtils.findPrimaryExeInDir(vcdsFrm.parentFile!!)?.absolutePath)
        val discovered = WineRuntimeUtils.discoverInstalledApps(prefix).map { it.absolutePath }
        assertTrue(discovered.contains(vcdsFrm.absolutePath))
        assertTrue(discovered.contains(vasyaMain.absolutePath))
        assertTrue(discovered.contains(vasyaVd.absolutePath))
        assertTrue(discovered.contains(forscan.absolutePath))
        assertTrue(discovered.contains(vagcom.absolutePath))
        assertEquals(vcdsFrm.absolutePath, discovered.first())
        assertFalse(discovered.any { it.contains("explorer.exe") })
        assertFalse(discovered.any { it.contains("VCScope.exe") })
        assertFalse(discovered.any { it.contains("LCode.exe") })
        assertFalse(discovered.any { it.contains("unins000.exe") })
        assertFalse(discovered.any { it.contains("vcredist_x86.exe") })
        assertFalse(discovered.any { it.contains("VCDSLoader.exe") })
    }

    @Test
    fun cleanInstalledAppFilesRefusesProtectedTopLevelDriveC() {
        val driveC = tempFolder.newFolder("drive_c")
        val sentinel = File(driveC, "Apps/FORScan/FORScan.exe").apply {
            parentFile?.mkdirs()
            writeText("keep")
        }
        val logs = mutableListOf<String>()
        val freed = WineRuntimeUtils.cleanInstalledAppFiles(
            appDir = driveC,
            keepHelpers = false,
            onLog = { logs.add(it) },
        )
        assertEquals(0L, freed)
        assertTrue(sentinel.isFile)
        assertTrue(logs.any { it.contains("Refused to clean protected top-level directory") })
    }

    @Test
    fun ranksRossTechGrandparentAndEnforcesFtdiBackupOwnerToken() {
        val driveC = tempFolder.newFolder("rank-drive-c")
        val nested = File(driveC, "Ross-Tech/VCDS/VCDS.exe").apply {
            parentFile?.mkdirs()
            writeBytes(buildMinimalPe32Bytes())
        }
        val other = File(driveC, "Apps/Other/Other.exe").apply {
            parentFile?.mkdirs()
            writeBytes(buildMinimalPe32Bytes())
        }
        assertTrue(WineRuntimeUtils.primaryExeRank(nested, driveC) > WineRuntimeUtils.primaryExeRank(other, driveC))

        val appDir = tempFolder.newFolder("ftdi-owner")
        val shim = File(tempFolder.newFolder("shim-dir"), "rt-usb.dll").apply { writeText("shim") }
        val orig = File(appDir, "RT-USB.dll").apply { writeText("original") }
        val backups = mutableListOf<Pair<File, File>>()
        WineRuntimeUtils.stageFtdiDllOverride(appDir, shim, "RT-USB.dll", backups, {}, ownerToken = "owner-A")
        assertEquals("shim", orig.readText())

        // Wrong owner cannot restore active session's staged DLL.
        WineRuntimeUtils.restoreOrphanedFtdiBackups(appDir, {}, isCleanTeardown = true, ownerToken = "owner-B")
        assertEquals("shim", orig.readText())

        // Matching owner cleanly restores original DLL.
        WineRuntimeUtils.restoreOrphanedFtdiBackups(appDir, {}, isCleanTeardown = true, ownerToken = "owner-A")
        assertEquals("original", orig.readText())
    }

    @Test
    fun formatFileSizeFormatsUnitsConsistently() {
        assertEquals("0 B", WineRuntimeUtils.formatFileSize(0L))
        assertEquals("512 B", WineRuntimeUtils.formatFileSize(512L))
        assertEquals("1.5 KB", WineRuntimeUtils.formatFileSize(1536L))
        assertEquals("2.0 MB", WineRuntimeUtils.formatFileSize(2L * 1024L * 1024L))
        assertEquals("1.25 GB", WineRuntimeUtils.formatFileSize((1.25 * 1024.0 * 1024.0 * 1024.0).toLong()))
    }

    @Test
    fun discoversDepth4TechstreamAndRanksMultiBrandExecutables() {
        val prefix = Files.createTempDirectory("vagwine-multibrand-apps").toFile()
        try {
            val pe32 = buildMinimalPe32Bytes()
            val techstreamDir = File(prefix, "drive_c/Program Files (x86)/Toyota Diagnostics/Techstream/bin").apply { mkdirs() }
            val mainMenu = File(techstreamDir, "MainMenu.exe").apply { writeBytes(pe32) }
            val helper = File(techstreamDir, "helper.exe").apply { writeBytes(pe32) }

            val discovered = WineRuntimeUtils.discoverInstalledApps(prefix)
            assertTrue("Expected depth-4 MainMenu.exe to be discovered", discovered.any { it.canonicalPath == mainMenu.canonicalPath })
            assertEquals("MainMenu.exe should rank above generic exe", mainMenu.canonicalPath, discovered.first().canonicalPath)
            assertTrue(WineRuntimeUtils.primaryExeRank(File("FORScan.exe")) == 90)
            assertTrue(WineRuntimeUtils.primaryExeRank(File("INPALOAD.exe")) == 90)
            assertTrue(WineRuntimeUtils.primaryExeRank(File("OP-COM.exe")) == 90)
            assertTrue(WineRuntimeUtils.primaryExeRank(File("MultiECUScan.exe")) == 90)
            assertTrue(WineRuntimeUtils.primaryExeRank(helper) == 50)
        } finally {
            prefix.deleteRecursively()
        }
    }

    @Test
    fun stageAndRestoreFtd2xxHandlesFreshAndPreExistingDlls() {
        val tmpRoot = Files.createTempDirectory("vagwine-ftd2xx-stage").toFile()
        try {
            val shim = File(tmpRoot, "rt-usb.dll").apply { writeText("shim-bytes") }
            val freshDir = File(tmpRoot, "syswow64").apply { mkdirs() }
            val existingDir = File(tmpRoot, "appdir").apply { mkdirs() }
            val origFtd = File(existingDir, "ftd2xx.dll").apply { writeText("orig-ftd2xx") }
            val backups = mutableListOf<Pair<File, File>>()

            WineRuntimeUtils.stageFtdiDllOverride(freshDir, shim, "ftd2xx.dll", backups, {}, ownerToken = "tok1")
            WineRuntimeUtils.stageFtdiDllOverride(existingDir, shim, "ftd2xx.dll", backups, {}, ownerToken = "tok1")
            assertEquals("shim-bytes", File(freshDir, "ftd2xx.dll").readText())
            assertEquals("shim-bytes", origFtd.readText())

            WineRuntimeUtils.restoreOrphanedFtdiBackups(freshDir, {}, isCleanTeardown = true, ownerToken = "tok1")
            WineRuntimeUtils.restoreOrphanedFtdiBackups(existingDir, {}, isCleanTeardown = true, ownerToken = "tok1")
            assertFalse("Staged ftd2xx.dll in fresh dir should be removed", File(freshDir, "ftd2xx.dll").exists())
            assertEquals("orig-ftd2xx", origFtd.readText())
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    @Test
    fun parsePassThruFunctionLibrariesExtractsSupportedSectionsOnly() {
        val reg = """
            WINE REGISTRY Version 2

            [Software\\OtherVendor\\Tool] 1700000000
            "FunctionLibrary"="C:\\Program Files (x86)\\Other\\ignored.dll"

            [Software\\Wow6432Node\\PassThruSupport.04.04\\XHorse - MVCI] 1700000001
            "Name"="XHorse - MVCI"
            "FunctionLibrary"="C:\\Program Files (x86)\\XHorse Electronics\\MVCI Driver for TOYOTA TIS\\MVCI32.dll"

            [Software\\PassThruSupport.05.00\\SampleJ2534] 1700000002
            "functionlibrary"="c:\\j2534\\driver\\\"quoted\"\\pt50.dll"

            [Software\\Wow6432Node\\PassThruSupport.04.04\\Dup] 1700000003
            "FunctionLibrary"="C:\\Program Files (x86)\\XHorse Electronics\\MVCI Driver for TOYOTA TIS\\MVCI32.dll"
        """.trimIndent()

        val libs = WineRuntimeUtils.parsePassThruFunctionLibraries(reg)
        assertEquals(
            listOf(
                "C:\\Program Files (x86)\\XHorse Electronics\\MVCI Driver for TOYOTA TIS\\MVCI32.dll",
                "c:\\j2534\\driver\\\"quoted\"\\pt50.dll",
            ),
            libs,
        )
    }

    @Test
    fun discoverPassThruDriverDirsResolvesCaseInsensitiveAndGuardsPaths() {
        val prefix = tempFolder.newFolder("passthru-prefix")
        val mvciDir = File(prefix, "drive_c/Program Files (x86)/XHorse Electronics/MVCI Driver for TOYOTA TIS").apply {
            mkdirs()
        }
        val sys32Dir = File(prefix, "drive_c/windows/system32").apply { mkdirs() }
        val syswowDir = File(prefix, "drive_c/windows/syswow64").apply { mkdirs() }
        val pt50Dir = File(prefix, "drive_c/CustomJ2534").apply { mkdirs() }
        assertTrue(sys32Dir.isDirectory && syswowDir.isDirectory)

        File(prefix, "system.reg").writeText(
            """
            WINE REGISTRY Version 2

            [Software\\Wow6432Node\\PassThruSupport.04.04\\XHorse - MVCI] 1
            "FunctionLibrary"="c:\\program files (x86)\\xhorse electronics\\mvci driver for toyota tis\\MVCI32.dll"

            [Software\\Wow6432Node\\PassThruSupport.04.04\\XHorse Dup] 2
            "FunctionLibrary"="C:\\Program Files (x86)\\XHorse Electronics\\MVCI Driver for TOYOTA TIS\\other.dll"

            [Software\\PassThruSupport.05.00\\Custom] 3
            "FunctionLibrary"="C:/customj2534/pt50.dll"

            [Software\\Wow6432Node\\PassThruSupport.04.04\\Sys32] 4
            "FunctionLibrary"="C:\\Windows\\System32\\foo.dll"

            [Software\\Wow6432Node\\PassThruSupport.04.04\\SysWow] 5
            "FunctionLibrary"="C:\\Windows\\SysWOW64\\bar.dll"

            [Software\\Wow6432Node\\PassThruSupport.04.04\\Traversal] 6
            "FunctionLibrary"="C:\\..\\outside\\evil.dll"

            [Software\\Wow6432Node\\PassThruSupport.04.04\\Missing] 7
            "FunctionLibrary"="C:\\DoesNotExist\\missing.dll"
            """.trimIndent(),
        )

        val dirs = WineRuntimeUtils.discoverPassThruDriverDirs(prefix).map { it.canonicalPath }
        assertEquals(
            listOf(mvciDir.canonicalPath, pt50Dir.canonicalPath),
            dirs,
        )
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

    private fun buildTarBytes(populate: (TarArchiveOutputStream) -> Unit): ByteArray {
        val baos = ByteArrayOutputStream()
        TarArchiveOutputStream(baos).use { tos ->
            populate(tos)
        }
        return baos.toByteArray()
    }
}
