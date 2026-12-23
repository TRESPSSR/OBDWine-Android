package io.github.trespssr.vagwine

import io.github.trespssr.vagwine.core.WineSerialPortRegistry
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WineSerialPortRegistryTest {
    @Test
    fun `adds ports section when missing and preserves trailing newline`() {
        val orig = "WINE REGISTRY Version 2\n\n[Software\\\\Wine\\\\Fonts]\n\"Foo\"=\"Bar\"\n"
        val patched = WineSerialPortRegistry.patchSystemRegCom1(orig, "/dev/pts/7")
        assertTrue(patched.contains("[Software\\\\Wine\\\\Ports]\n\"COM1\"=\"/dev/pts/7\"\n"))
        assertTrue(patched.contains("[Software\\\\Wine\\\\Fonts]\n\"Foo\"=\"Bar\"\n"))
    }

    @Test
    fun `replaces com1 in timestamped ports section without disturbing siblings`() {
        val orig = """
            [Software\\Wine\\Ports] 1700000000
            "COM1"="/dev/pts/1"
            "COM2"="/dev/pts/2"

            [Other\\Section]
            "A"="B"
        """.trimIndent() + "\n"
        val patched = WineSerialPortRegistry.patchSystemRegCom1(orig, "/dev/pts/9")
        assertTrue(patched.contains("\"COM1\"=\"/dev/pts/9\""))
        assertTrue(patched.contains("\"COM2\"=\"/dev/pts/2\""))
        assertFalse(patched.contains("/dev/pts/1"))
        assertTrue(patched.contains("[Other\\\\Section]\n\"A\"=\"B\""))
    }

    @Test
    fun `clears com1 while keeping com2 and skips noop writes`() {
        val orig = "[Software\\\\Wine\\\\Ports] 1700000000\n\"COM1\"=\"/dev/pts/4\"\n\"COM2\"=\"/dev/pts/5\"\n"
        val cleared = WineSerialPortRegistry.patchSystemRegCom1(orig, null)
        assertFalse(cleared.contains("COM1"))
        assertTrue(cleared.contains("\"COM2\"=\"/dev/pts/5\""))
        assertEquals(cleared, WineSerialPortRegistry.patchSystemRegCom1(cleared, null))
    }

    @Test
    fun `syncCom1Port invokes beforeWrite only when changed`() {
        val tmpDir = Files.createTempDirectory("vagwine-ports-test").toFile()
        try {
            val reg = File(tmpDir, "system.reg")
            reg.writeText("[Software\\\\Wine\\\\Ports]\n", Charsets.UTF_8)
            var kills = 0
            val changed = WineSerialPortRegistry.syncCom1Port(tmpDir, "/dev/pts/12", { kills++ }) {}
            assertTrue(changed)
            assertEquals(1, kills)
            assertTrue(reg.readText(Charsets.UTF_8).contains("\"COM1\"=\"/dev/pts/12\""))

            val changedAgain = WineSerialPortRegistry.syncCom1Port(tmpDir, "/dev/pts/12", { kills++ }) {}
            assertFalse(changedAgain)
            assertEquals(1, kills)

            val cleared = WineSerialPortRegistry.syncCom1Port(tmpDir, null, { kills++ }) {}
            assertTrue(cleared)
            assertEquals(2, kills)
            assertFalse(reg.readText(Charsets.UTF_8).contains("COM1"))
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun `replaces case insensitive com1 escapes special path chars and skips missing reg`() {
        val orig = "[Software\\\\Wine\\\\Ports]\n\"com1\"=\"/dev/pts/1\"\n\"COM2\"=\"/dev/pts/2\"\n"
        val path = "/tmp/my \"pts\" \\ 9"
        val patched = WineSerialPortRegistry.patchSystemRegCom1(orig, path)
        assertTrue(patched.contains("\"COM1\"=\"/tmp/my \\\"pts\\\" \\\\ 9\""))
        assertFalse(patched.contains("\"com1\"="))
        assertTrue(patched.contains("\"COM2\"=\"/dev/pts/2\""))

        val emptyDir = Files.createTempDirectory("vagwine-ports-missing").toFile()
        try {
            var beforeWrites = 0
            var logs = 0
            val changed = WineSerialPortRegistry.syncCom1Port(emptyDir, "/dev/pts/3", { beforeWrites++ }) { logs++ }
            assertFalse(changed)
            assertEquals(0, beforeWrites)
            assertEquals(0, logs)
        } finally {
            emptyDir.deleteRecursively()
        }
    }
}
