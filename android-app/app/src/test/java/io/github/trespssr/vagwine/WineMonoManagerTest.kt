package io.github.trespssr.vagwine

import io.github.trespssr.vagwine.core.WineMonoManager
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WineMonoManagerTest {
    @Test
    fun `buildWindowsMonoPath converts unix path to Z drive path`() {
        assertEquals(
            "Z:\\data\\user\\0\\io.github.trespssr.vagwine\\files\\wine-addons\\mono\\wine-mono-11.3.0",
            WineMonoManager.buildWindowsMonoPath(
                "/data/user/0/io.github.trespssr.vagwine/files/wine-addons/mono/wine-mono-11.3.0",
            ),
        )
    }

    @Test
    fun `isInstalledInDir requires both x86 and arm64 libmono dlls`() {
        val tmpDir = Files.createTempDirectory("vagwine-mono-test").toFile()
        try {
            val monoDir = WineMonoManager.monoInstallDir(tmpDir)
            assertFalse(WineMonoManager.isInstalledInDir(monoDir))
            val binDir = File(monoDir, "bin").apply { mkdirs() }
            File(binDir, "libmono-2.0-x86.dll").writeText("mz")
            assertFalse(WineMonoManager.isInstalledInDir(monoDir))
            File(binDir, "libmono-2.0-arm64.dll").writeText("mz")
            assertTrue(WineMonoManager.isInstalledInDir(monoDir))
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun `linkIntoWineDir creates symlink pointing at installed mono directory`() {
        val tmpDir = Files.createTempDirectory("vagwine-mono-link").toFile()
        try {
            val monoDir = WineMonoManager.monoInstallDir(tmpDir)
            val binDir = File(monoDir, "bin").apply { mkdirs() }
            File(binDir, "libmono-2.0-x86.dll").writeText("mz")
            File(binDir, "libmono-2.0-arm64.dll").writeText("mz")
            val wineDir = File(tmpDir, "wine").apply { mkdirs() }

            val logs = mutableListOf<String>()
            assertTrue(WineMonoManager.linkIntoWineDir(monoDir, wineDir) { logs += it })
            val link = File(wineDir, "share/wine/mono/wine-mono-${WineMonoManager.MONO_VERSION}")
            assertTrue(Files.isSymbolicLink(link.toPath()))
            assertEquals(monoDir.absolutePath, Files.readSymbolicLink(link.toPath()).toString())
            // Calling again is idempotent.
            assertTrue(WineMonoManager.linkIntoWineDir(monoDir, wineDir) { logs += it })
        } finally {
            tmpDir.deleteRecursively()
        }
    }
}
