package io.github.trespssr.vagwine

import io.github.trespssr.vagwine.core.NonRootRuntimeBootstrapper
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import org.apache.commons.compress.archivers.ar.ArArchiveEntry
import org.apache.commons.compress.archivers.ar.ArArchiveOutputStream
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream
import org.apache.commons.compress.compressors.zstandard.ZstdCompressorOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class NonRootDebExtractionTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun extractsZstdCompressedDebPayload() {
        val payload = "#!/bin/sh\necho box64-ok\n".toByteArray(Charsets.UTF_8)
        val tarBytes = buildTarBytes("./usr/local/bin/box64", payload)
        val zstBytes = ByteArrayOutputStream().use { baos ->
            ZstdCompressorOutputStream(baos).use { it.write(tarBytes) }
            baos.toByteArray()
        }
        val controlGz = ByteArrayOutputStream().use { baos ->
            GzipCompressorOutputStream(baos).use { it.write(buildTarBytes("./control", "Package: box64-android\n".toByteArray())) }
            baos.toByteArray()
        }

        val debFile = tempFolder.newFile("box64-android.deb")
        writeDeb(
            debFile = debFile,
            entries = listOf(
                "debian-binary" to "2.0\n".toByteArray(),
                "control.tar.gz" to controlGz,
                "data.tar.zst" to zstBytes,
            ),
        )

        val destDir = tempFolder.newFolder("rootfs")
        NonRootRuntimeBootstrapper.extractDebArchive(debFile, destDir)

        val extracted = File(destDir, "usr/local/bin/box64")
        assertTrue(extracted.isFile)
        assertEquals(payload.toList(), extracted.readBytes().toList())
    }

    @Test
    fun throwsOnUnsupportedOrMissingDebDataArchive() {
        val badCompDeb = tempFolder.newFile("unsupported.deb")
        writeDeb(
            debFile = badCompDeb,
            entries = listOf(
                "debian-binary" to "2.0\n".toByteArray(),
                "data.tar.lz4" to byteArrayOf(1, 2, 3, 4),
            ),
        )
        val destA = tempFolder.newFolder("destA")
        assertThrows(IllegalStateException::class.java) {
            NonRootRuntimeBootstrapper.extractDebArchive(badCompDeb, destA)
        }

        val missingDataDeb = tempFolder.newFile("missing-data.deb")
        writeDeb(
            debFile = missingDataDeb,
            entries = listOf("debian-binary" to "2.0\n".toByteArray()),
        )
        val destB = tempFolder.newFolder("destB")
        assertThrows(IllegalStateException::class.java) {
            NonRootRuntimeBootstrapper.extractDebArchive(missingDataDeb, destB)
        }
    }

    private fun buildTarBytes(path: String, content: ByteArray): ByteArray {
        val baos = ByteArrayOutputStream()
        TarArchiveOutputStream(baos).use { tar ->
            tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
            val entry = TarArchiveEntry(path).apply {
                size = content.size.toLong()
                mode = 0b111_101_101
            }
            tar.putArchiveEntry(entry)
            tar.write(content)
            tar.closeArchiveEntry()
        }
        return baos.toByteArray()
    }

    private fun writeDeb(debFile: File, entries: List<Pair<String, ByteArray>>) {
        ArArchiveOutputStream(FileOutputStream(debFile)).use { ar ->
            for ((name, bytes) in entries) {
                ar.putArchiveEntry(ArArchiveEntry(name, bytes.size.toLong()))
                ar.write(bytes)
                ar.closeArchiveEntry()
            }
        }
    }
}
