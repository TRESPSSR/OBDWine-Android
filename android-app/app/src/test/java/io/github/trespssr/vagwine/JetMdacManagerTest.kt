package io.github.trespssr.vagwine

import io.github.trespssr.vagwine.core.JetMdacManager
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class JetMdacManagerTest {
    @Test
    fun `isInstalledInPrefix requires marker and core non-symlink dlls`() {
        val tmpDir = Files.createTempDirectory("vagwine-jet-test").toFile()
        try {
            assertFalse(JetMdacManager.isInstalledInPrefix(tmpDir))
            File(tmpDir, JetMdacManager.MARKER_FILE).writeText("drive_c/windows/syswow64/msjet40.dll\n")
            assertFalse(JetMdacManager.isInstalledInPrefix(tmpDir))

            val syswow64 = File(tmpDir, "drive_c/windows/syswow64").apply { mkdirs() }
            for (name in listOf("msjetoledb40.dll", "msjet40.dll", "oledb32.dll", "msado15.dll")) {
                File(syswow64, name).writeText("dll")
            }
            assertFalse(JetMdacManager.isInstalledInPrefix(tmpDir))

            val dummyTarget = File(tmpDir, "builtin-msxml3.dll").apply { writeText("stub") }
            val msxmlLink = File(syswow64, "msxml3.dll")
            Files.createSymbolicLink(msxmlLink.toPath(), dummyTarget.toPath())
            assertFalse(JetMdacManager.isInstalledInPrefix(tmpDir))

            msxmlLink.delete()
            msxmlLink.writeText("native-msxml3")
            assertTrue(JetMdacManager.isInstalledInPrefix(tmpDir))
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun `copyFileReplacingSymlink replaces symlink without modifying symlink target`() {
        val tmpDir = Files.createTempDirectory("vagwine-jet-symlink").toFile()
        try {
            val sharedTarget = File(tmpDir, "wine-builtin.dll").apply { writeText("ORIGINAL") }
            val source = File(tmpDir, "native.dll").apply { writeText("NATIVE") }
            val linkDst = File(tmpDir, "syswow64/msado15.dll").apply { parentFile?.mkdirs() }
            Files.createSymbolicLink(linkDst.toPath(), sharedTarget.toPath())

            JetMdacManager.copyFileReplacingSymlink(source, linkDst)

            assertFalse(Files.isSymbolicLink(linkDst.toPath()))
            assertEquals("NATIVE", linkDst.readText())
            assertEquals("ORIGINAL", sharedTarget.readText())
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun `mapJetDllTargetName renames msjetol1 to msjetoledb40`() {
        assertEquals("msjetoledb40.dll", JetMdacManager.mapJetDllTargetName("MSJETOL1.DLL"))
        assertEquals("msjet40.dll", JetMdacManager.mapJetDllTargetName("MSJET40.DLL"))
    }

    @Test
    fun `mapMsxml3TargetName strips merge-module guid suffixes and filters unrelated files`() {
        assertEquals(
            "msxml3.dll",
            JetMdacManager.mapMsxml3TargetName("msxml3.dll.C8C0673E_50E5_4AC4_817B_C0E4C4466990"),
        )
        assertEquals(
            "msxml3a.dll",
            JetMdacManager.mapMsxml3TargetName("MSXML3A.DLL.C8C0673E_50E5_4AC4_817B_C0E4C4466990"),
        )
        assertEquals("msxml3r.dll", JetMdacManager.mapMsxml3TargetName("msxml3r.dll"))
        assertNull(JetMdacManager.mapMsxml3TargetName("msxmlx.inf.A2CDD4E1_ADB3_473C_BD47_FE5024412C07"))
        assertNull(JetMdacManager.mapMsxml3TargetName("msxml3.dll_other"))
    }

    @Test
    fun `resolveRecordedFilesForRemoval blocks traversal and absolute paths`() {
        val tmpDir = Files.createTempDirectory("vagwine-jet-rm").toFile()
        try {
            val prefix = File(tmpDir, "prefix").apply { mkdirs() }
            val good = File(prefix, "drive_c/windows/syswow64/msjet40.dll").apply {
                parentFile?.mkdirs()
                writeText("ok")
            }
            val outside = File(tmpDir, "outside.dll").apply { writeText("keep") }

            val resolved = JetMdacManager.resolveRecordedFilesForRemoval(
                prefix,
                listOf(
                    "drive_c/windows/syswow64/msjet40.dll",
                    "../outside.dll",
                    "drive_c/../outside.dll",
                    "drive_c/windows/syswow64/../../../outside.dll",
                    outside.absolutePath,
                    "drive_c/..",
                    "",
                ),
            )
            assertEquals(listOf(good.canonicalPath), resolved.map { it.canonicalPath })
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun `registry helpers cover every DllOverride entry`() {
        val installReg = JetMdacManager.buildDllOverridesRegContent()
        val removeReg = JetMdacManager.buildRemoveDllOverridesRegContent()
        assertTrue(installReg.startsWith("Windows Registry Editor Version 5.00\r\n"))
        assertTrue(removeReg.startsWith("Windows Registry Editor Version 5.00\r\n"))
        for (dll in JetMdacManager.DLL_OVERRIDES) {
            assertTrue(installReg.contains("\"$dll\"=\"native,builtin\"\r\n"))
            assertTrue(removeReg.contains("\"$dll\"=-\r\n"))
        }
    }
}
