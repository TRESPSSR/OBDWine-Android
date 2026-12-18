package io.github.trespssr.vagwine

import io.github.trespssr.vagwine.core.AppFilesBrowser
import java.io.File
import java.nio.charset.Charset
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppFilesBrowserTest {
    @Test
    fun `lists directories first alphabetically and files newest first inside sandbox`() {
        val root = Files.createTempDirectory("vagwine-browser").toFile()
        try {
            val subB = File(root, "Scans").apply { mkdirs() }
            val subA = File(root, "Debug").apply { mkdirs() }
            val older = File(root, "old-log.txt").apply {
                writeText("old")
                setLastModified(1_000_000L)
            }
            val newer = File(root, "new-scan.txt").apply {
                writeText("new")
                setLastModified(2_000_000L)
            }
            val binary = File(root, "VCDS.exe").apply {
                writeBytes(byteArrayOf(0x4D, 0x5A))
                setLastModified(500_000L)
            }

            val entries = AppFilesBrowser.listDirectory(root, root)
            assertEquals(listOf("Debug", "Scans", "new-scan.txt", "old-log.txt", "VCDS.exe"), entries.map { it.name })
            assertTrue(entries[0].isDirectory)
            assertTrue(entries[1].isDirectory)
            assertTrue(entries[2].isViewableText)
            assertTrue(entries[2].canDelete)
            assertFalse(entries[4].isViewableText)
            assertFalse(entries[4].canDelete)

            // Sandbox escape rejection
            val outside = File(root.parentFile, "outside")
            assertFalse(AppFilesBrowser.isInsideSandbox(outside, root))
            assertTrue(AppFilesBrowser.listDirectory(outside, root).isEmpty())
            assertTrue(subA.isDirectory && subB.isDirectory && older.isFile && newer.isFile && binary.isFile)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `decodes both UTF-8 and Russian CP1251 reports and honors maxBytes limit`() {
        val root = Files.createTempDirectory("vagwine-cp1251").toFile()
        try {
            val cp1251File = File(root, "CodingLog.TXT")
            val russianText = "Адрес 01: Электроника двигателя\r\nКодировка: 01250012032401080000"
            cp1251File.writeBytes(russianText.toByteArray(Charset.forName("windows-1251")))

            val (decoded, truncated) = AppFilesBrowser.readTextSmart(cp1251File, maxBytes = 4096)
            assertFalse(truncated)
            assertTrue(decoded.contains("Электроника двигателя"))

            val utf8File = File(root, "utf8.log")
            utf8File.writeText("0123456789ABCDEF", Charsets.UTF_8)
            val (partial, isTrunc) = AppFilesBrowser.readTextSmart(utf8File, maxBytes = 10)
            assertTrue(isTrunc)
            assertEquals("0123456789", partial)

            val cyrFile = File(root, "russian-utf8.log")
            cyrFile.writeText("Привет", Charsets.UTF_8) // 12 bytes in UTF-8 (2 bytes per Cyrillic letter)
            val (splitCyr, cyrTrunc) = AppFilesBrowser.readTextSmart(cyrFile, maxBytes = 5)
            assertTrue(cyrTrunc)
            assertEquals("Пр", splitCyr)
        } finally {
            root.deleteRecursively()
        }
    }
}
