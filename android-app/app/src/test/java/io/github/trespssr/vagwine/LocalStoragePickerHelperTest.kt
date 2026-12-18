package io.github.trespssr.vagwine

import io.github.trespssr.vagwine.core.LocalStoragePickerHelper
import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class LocalStoragePickerHelperTest {
    private lateinit var tempDir: File

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("local_picker_test").toFile()
    }

    @After
    fun tearDown() {
        tempDir.deleteRecursively()
    }

    @Test
    fun listEntries_sortsDirsFirstAndFiltersByExtension() {
        File(tempDir, "zeta_dir").mkdirs()
        File(tempDir, "Alpha_dir").mkdirs()
        File(tempDir, ".hidden_dir").mkdirs()
        File(tempDir, "VCDS-Installer.EXE").writeText("exe")
        File(tempDir, "notes.txt").writeText("txt")
        File(tempDir, ".hidden.exe").writeText("hidden")

        val filtered = LocalStoragePickerHelper.listEntries(
            dir = tempDir,
            allowedExtensions = setOf("exe"),
            showAllFiles = false,
        )
        assertEquals(
            listOf("Alpha_dir", "zeta_dir", "VCDS-Installer.EXE"),
            filtered.map { it.name },
        )

        val all = LocalStoragePickerHelper.listEntries(
            dir = tempDir,
            allowedExtensions = setOf("exe"),
            showAllFiles = true,
        )
        assertEquals(
            listOf(".hidden_dir", "Alpha_dir", "zeta_dir", ".hidden.exe", "notes.txt", "VCDS-Installer.EXE"),
            all.map { it.name },
        )
    }

    @Test
    fun listEntries_nonExistentDirReturnsEmptyList() {
        val missing = File(tempDir, "does-not-exist")
        assertTrue(LocalStoragePickerHelper.listEntries(missing, setOf("exe"), showAllFiles = false).isEmpty())
    }

    @Test
    fun folderContainsAppExe_detectsKnownAppBinaries() {
        val emptyDir = File(tempDir, "empty").apply { mkdirs() }
        File(emptyDir, "readme.txt").writeText("hi")
        File(emptyDir, "rt-usb.dll").writeText("dll")
        assertFalse(LocalStoragePickerHelper.folderContainsAppExe(emptyDir))

        for (name in listOf("VCDS.exe", "vcds.exel", "VCDS-32.exe", "VCDSLoader.exe", "VIIPlusLoader.exe")) {
            val sub = File(tempDir, "dir_$name").apply { mkdirs() }
            File(sub, name).writeText("bin")
            assertTrue("Expected $name to match", LocalStoragePickerHelper.folderContainsAppExe(sub))
        }
    }

    @Test
    fun formatFileSize_formatsBytesKilobytesMegabytes() {
        assertEquals("512 B", LocalStoragePickerHelper.formatFileSize(512L))
        assertEquals("2.0 KB", LocalStoragePickerHelper.formatFileSize(2048L))
        assertEquals("1.5 MB", LocalStoragePickerHelper.formatFileSize((1.5 * 1024 * 1024).toLong()))
    }
}
