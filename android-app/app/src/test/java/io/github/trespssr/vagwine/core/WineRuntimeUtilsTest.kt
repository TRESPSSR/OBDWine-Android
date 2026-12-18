package io.github.trespssr.vagwine.core

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.file.Files
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream
import org.apache.commons.compress.compressors.xz.XZCompressorOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WineRuntimeUtilsTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun writeBytesAtomicallyIfChangedPreservesOpenFileAndSkipsIdentical() {
        val dir = tempFolder.newFolder("shims")
        val target = File(dir, "libtest.so")
        val v1 = "first-so-image".toByteArray(Charsets.UTF_8)
        val v2 = "second-so-image-updated".toByteArray(Charsets.UTF_8)

        assertTrue(WineRuntimeUtils.writeBytesAtomicallyIfChanged(target, v1, executable = true))
        assertArrayEquals(v1, target.readBytes())
        assertTrue(target.canExecute())

        val ino1 = Files.getAttribute(target.toPath(), "unix:ino")
        assertFalse(WineRuntimeUtils.writeBytesAtomicallyIfChanged(target, v1, executable = true))
        assertEquals(ino1, Files.getAttribute(target.toPath(), "unix:ino"))

        FileInputStream(target).use { openStream ->
            assertTrue(WineRuntimeUtils.writeBytesAtomicallyIfChanged(target, v2, executable = true))
            val ino2 = Files.getAttribute(target.toPath(), "unix:ino")
            assertNotEquals(ino1, ino2)
            assertArrayEquals(v1, openStream.readBytes())
        }
        assertArrayEquals(v2, target.readBytes())
    }

    @Test
    fun isWinePrefixReadyRequiresFullSystemRegAndKernel32() {
        val prefix = tempFolder.newFolder("prefix")
        val systemReg = File(prefix, "system.reg")
        val kernel32 = File(prefix, "drive_c/windows/system32/kernel32.dll")
        val wow64Kernel32 = File(prefix, "drive_c/windows/syswow64/kernel32.dll")

        assertFalse(WineRuntimeUtils.isWinePrefixReady(prefix))

        systemReg.writeBytes(ByteArray(579) { 0x41 })
        assertFalse(WineRuntimeUtils.isWinePrefixReady(prefix))

        systemReg.writeBytes(ByteArray(8192) { 0x41 })
        assertFalse(WineRuntimeUtils.isWinePrefixReady(prefix))

        kernel32.parentFile?.mkdirs()
        kernel32.writeBytes(byteArrayOf(0x4d, 0x5a))
        assertFalse(WineRuntimeUtils.isWinePrefixReady(prefix))

        wow64Kernel32.parentFile?.mkdirs()
        wow64Kernel32.writeBytes(byteArrayOf(0x4d, 0x5a))
        assertTrue(WineRuntimeUtils.isWinePrefixReady(prefix))
    }

    @Test
    fun ensureDosDevicesLinksCreatesAndKeepsDriveSymlinksIdempotently() {
        val prefix = tempFolder.newFolder("prefix-links")
        WineRuntimeUtils.ensureDosDevicesLinks(prefix)

        val driveCDir = File(prefix, "drive_c")
        val cLink = File(prefix, "dosdevices/c:").toPath()
        val zLink = File(prefix, "dosdevices/z:").toPath()
        assertTrue(driveCDir.isDirectory)
        assertTrue(Files.isSymbolicLink(cLink))
        assertTrue(Files.exists(cLink))
        assertTrue(Files.isSymbolicLink(zLink))
        assertEquals("../drive_c", Files.readSymbolicLink(cLink).toString())
        assertEquals("/", Files.readSymbolicLink(zLink).toString())

        WineRuntimeUtils.ensureDosDevicesLinks(prefix)
        assertEquals("../drive_c", Files.readSymbolicLink(cLink).toString())
        assertEquals("/", Files.readSymbolicLink(zLink).toString())

        Files.delete(cLink)
        Files.createSymbolicLink(cLink, java.nio.file.Paths.get("../missing_drive"))
        WineRuntimeUtils.ensureDosDevicesLinks(prefix)
        assertEquals("../drive_c", Files.readSymbolicLink(cLink).toString())
        assertTrue(Files.exists(cLink))
    }

    @Test
    fun extractTarArchiveHandlesFilesSymlinksAndHardlinksSafely() {
        val srcArchive = tempFolder.newFile("bundle.tar.xz")
        val destDir = tempFolder.newFolder("wine-out")
        val binPayload = "#!/bin/sh\necho ok\n".toByteArray(Charsets.UTF_8)

        FileOutputStream(srcArchive).use { fos ->
            XZCompressorOutputStream(fos).use { xzos ->
                TarArchiveOutputStream(xzos).use { tos ->
                    val fileEntry = TarArchiveEntry("bin/wine").apply {
                        size = binPayload.size.toLong()
                        mode = 0b111_101_101
                    }
                    tos.putArchiveEntry(fileEntry)
                    tos.write(binPayload)
                    tos.closeArchiveEntry()

                    val symEntry = TarArchiveEntry("bin/wine64", TarArchiveEntry.LF_SYMLINK).apply {
                        linkName = "wine"
                    }
                    tos.putArchiveEntry(symEntry)
                    tos.closeArchiveEntry()

                    val linkEntry = TarArchiveEntry("bin/7zz", TarArchiveEntry.LF_LINK).apply {
                        linkName = "bin/wine"
                    }
                    tos.putArchiveEntry(linkEntry)
                    tos.closeArchiveEntry()
                }
            }
        }

        WineRuntimeUtils.extractTarArchive(srcArchive, destDir)

        val wineBin = File(destDir, "bin/wine")
        val wineSym = File(destDir, "bin/wine64")
        val sevenZipHardlink = File(destDir, "bin/7zz")
        assertTrue(wineBin.isFile)
        assertTrue(wineBin.canExecute())
        assertArrayEquals(binPayload, wineBin.readBytes())
        assertTrue(Files.isSymbolicLink(wineSym.toPath()))
        assertEquals("wine", Files.readSymbolicLink(wineSym.toPath()).toString())
        assertTrue(sevenZipHardlink.isFile)
        assertArrayEquals(binPayload, sevenZipHardlink.readBytes())
    }

    @Test
    fun isWineProcessCmdlineMatchesOnlyWineProcessesAndNeverAppZygote() {
        val wineDir = "/data/user/0/io.github.trespssr.vagwine/files/wine"
        val prefixDir = "/data/user/0/io.github.trespssr.vagwine/files/wine-prefix"

        assertTrue(
            WineRuntimeUtils.isWineProcessCmdline(
                cmdline = "$wineDir/bin/wine explorer /desktop=VagWine,1024x768 VCDSLoader.exe",
                exePath = "/system/bin/linker64",
                wineDirPath = wineDir,
                prefixDirPath = prefixDir,
            ),
        )
        assertTrue(
            WineRuntimeUtils.isWineProcessCmdline(
                cmdline = "C:\\Ross-Tech\\VCDS\\VCDS.exe",
                exePath = "$wineDir/bin/wine-preloader",
                wineDirPath = wineDir,
                prefixDirPath = prefixDir,
            ),
        )
        assertFalse(
            WineRuntimeUtils.isWineProcessCmdline(
                cmdline = "io.github.trespssr.vagwine:x11",
                exePath = "/system/bin/app_process64",
                wineDirPath = wineDir,
                prefixDirPath = prefixDir,
            ),
        )
        assertFalse(
            WineRuntimeUtils.isWineProcessCmdline(
                cmdline = "com.termux.x11",
                exePath = "/system/bin/app_process64",
                wineDirPath = wineDir,
                prefixDirPath = prefixDir,
            ),
        )
    }

    @Test
    fun deduplicatePrefixDllsReplacesIdenticalDllsWithSymlinksAndPreservesModifiedFiles() {
        val wineDir = tempFolder.newFolder("wine-dedup")
        val prefixDir = tempFolder.newFolder("prefix-dedup")
        val aarchPe = File(wineDir, "lib/wine/aarch64-windows").apply { mkdirs() }
        val i386Pe = File(wineDir, "lib/wine/i386-windows").apply { mkdirs() }
        val sys32 = File(prefixDir, "drive_c/windows/system32").apply { mkdirs() }
        val syswow = File(prefixDir, "drive_c/windows/syswow64").apply { mkdirs() }

        val payload64 = ByteArray(16384) { (it % 251).toByte() }
        val payload32 = ByteArray(8192) { ((it * 7) % 199).toByte() }
        val modifiedPayload = ByteArray(16384) { 0x5A }

        val srcK32 = File(aarchPe, "kernel32.dll").apply { writeBytes(payload64) }
        val srcMod = File(aarchPe, "custom.dll").apply { writeBytes(payload64) }
        val srcWowK32 = File(i386Pe, "kernel32.dll").apply { writeBytes(payload32) }

        val dstK32 = File(sys32, "kernel32.dll").apply { writeBytes(payload64) }
        val dstMod = File(sys32, "custom.dll").apply { writeBytes(modifiedPayload) }
        val dstWowK32 = File(syswow, "kernel32.dll").apply { writeBytes(payload32) }

        val stats = WineRuntimeUtils.deduplicatePrefixDlls(wineDir, prefixDir) {}
        assertEquals(2, stats.linkedFiles)
        assertEquals((payload64.size + payload32.size).toLong(), stats.bytesSaved)
        assertTrue(Files.isSymbolicLink(dstK32.toPath()))
        assertEquals(srcK32.absolutePath, Files.readSymbolicLink(dstK32.toPath()).toString())
        assertTrue(Files.isSymbolicLink(dstWowK32.toPath()))
        assertEquals(srcWowK32.absolutePath, Files.readSymbolicLink(dstWowK32.toPath()).toString())
        assertFalse(Files.isSymbolicLink(dstMod.toPath()))
        assertArrayEquals(modifiedPayload, dstMod.readBytes())

        // Idempotent second pass skips already-linked files.
        val secondPass = WineRuntimeUtils.deduplicatePrefixDlls(wineDir, prefixDir) {}
        assertEquals(0, secondPass.linkedFiles)
        assertEquals(0L, secondPass.bytesSaved)
        assertFalse(srcMod.isDirectory)
    }

    @Test
    fun extractTarArchiveDetectsGzipByMagicBytesAndOverwritesDanglingSymlinkSafely() {
        val binBundle = tempFolder.newFile("archive.bin")
        val destDir = tempFolder.newFolder("gzip-out")
        val binDir = File(destDir, "bin").apply { mkdirs() }
        val outsideTarget = File(destDir.parentFile, "do-not-delete.txt").apply { writeText("keep") }
        val existingLink = File(binDir, "wine64").toPath()
        Files.createSymbolicLink(existingLink, outsideTarget.toPath())

        val payload = "#!/bin/sh\n".toByteArray(Charsets.UTF_8)
        FileOutputStream(binBundle).use { fos ->
            GzipCompressorOutputStream(fos).use { gzos ->
                TarArchiveOutputStream(gzos).use { tos ->
                    val fileEntry = TarArchiveEntry("bin/wine").apply {
                        size = payload.size.toLong()
                        mode = 0b111_101_101
                    }
                    tos.putArchiveEntry(fileEntry)
                    tos.write(payload)
                    tos.closeArchiveEntry()

                    val symEntry = TarArchiveEntry("bin/wine64", TarArchiveEntry.LF_SYMLINK).apply {
                        linkName = "wine"
                    }
                    tos.putArchiveEntry(symEntry)
                    tos.closeArchiveEntry()
                }
            }
        }

        WineRuntimeUtils.extractTarArchive(binBundle, destDir)

        assertTrue(outsideTarget.isFile)
        assertEquals("keep", outsideTarget.readText())
        assertTrue(Files.isSymbolicLink(existingLink))
        assertEquals("wine", Files.readSymbolicLink(existingLink).toString())
    }

    @Test
    fun restoreOrphanedFtdiBackupsRestoresOriginalDllAndDeletesBackup() {
        val appDir = tempFolder.newFolder("app-restore")
        val orig = File(appDir, "rt-usb.dll").apply { writeText("shim") }
        val bak = File(appDir, "rt-usb.dll.vagwine-orig").apply { writeText("genuine-dll") }

        WineRuntimeUtils.restoreOrphanedFtdiBackups(appDir) {}

        assertEquals("genuine-dll", orig.readText())
        assertFalse(bak.exists())
    }
}
