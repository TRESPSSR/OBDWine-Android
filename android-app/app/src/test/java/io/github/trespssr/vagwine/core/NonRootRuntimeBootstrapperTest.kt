package io.github.trespssr.vagwine.core

import java.io.File
import java.io.FileInputStream
import java.nio.file.Files
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class NonRootRuntimeBootstrapperTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun writeBytesAtomicallyIfChangedPreservesOpenFileAndSkipsIdentical() {
        val dir = tempFolder.newFolder("shims")
        val target = File(dir, "libtest.so")
        val v1 = "first-so-image".toByteArray(Charsets.UTF_8)
        val v2 = "second-so-image-updated".toByteArray(Charsets.UTF_8)

        assertTrue(NonRootRuntimeBootstrapper.writeBytesAtomicallyIfChanged(target, v1, executable = true))
        assertArrayEquals(v1, target.readBytes())
        assertTrue(target.canExecute())

        val ino1 = Files.getAttribute(target.toPath(), "unix:ino")
        assertFalse(NonRootRuntimeBootstrapper.writeBytesAtomicallyIfChanged(target, v1, executable = true))
        assertEquals(ino1, Files.getAttribute(target.toPath(), "unix:ino"))

        // Hold an open stream across an updated write to verify atomic rename does not truncate in-place.
        FileInputStream(target).use { openStream ->
            assertTrue(NonRootRuntimeBootstrapper.writeBytesAtomicallyIfChanged(target, v2, executable = true))
            val ino2 = Files.getAttribute(target.toPath(), "unix:ino")
            assertNotEquals(ino1, ino2)
            assertArrayEquals(v1, openStream.readBytes())
        }
        assertArrayEquals(v2, target.readBytes())
    }

    @Test
    fun ensureHostsAndResolvConfHandlesBlockedAndAllowedModes() {
        val rootfs = tempFolder.newFolder("rootfs")
        NonRootRuntimeBootstrapper.ensureHostsAndResolvConf(rootfs, allowNet = false)

        val hosts = File(rootfs, "etc/hosts")
        val resolv = File(rootfs, "etc/resolv.conf")
        assertTrue(resolv.isFile)
        assertTrue(resolv.readText().contains("1.1.1.1"))
        assertTrue(hosts.readText().contains("0.0.0.0 update.ross-tech.com"))

        NonRootRuntimeBootstrapper.ensureHostsAndResolvConf(rootfs, allowNet = true)
        val unblocked = hosts.readText()
        assertFalse(unblocked.contains("update.ross-tech.com"))
        assertTrue(unblocked.contains("127.0.0.1 localhost"))
    }

    @Test
    fun isWinePrefixReadyRequiresFullSystemRegAndKernel32() {
        val prefix = tempFolder.newFolder("prefix")
        val systemReg = File(prefix, "system.reg")
        val kernel32 = File(prefix, "drive_c/windows/system32/kernel32.dll")

        assertFalse(NonRootRuntimeBootstrapper.isWinePrefixReady(prefix))

        // Tiny interrupted v3 stub without kernel32.dll must not be treated as ready.
        systemReg.writeBytes(ByteArray(579) { 0x41 })
        assertFalse(NonRootRuntimeBootstrapper.isWinePrefixReady(prefix))

        // Large system.reg without kernel32.dll is still incomplete.
        systemReg.writeBytes(ByteArray(8192) { 0x41 })
        assertFalse(NonRootRuntimeBootstrapper.isWinePrefixReady(prefix))

        // Complete prefix passes.
        kernel32.parentFile?.mkdirs()
        kernel32.writeBytes(byteArrayOf(0x4d, 0x5a))
        assertTrue(NonRootRuntimeBootstrapper.isWinePrefixReady(prefix))
    }

    @Test
    fun ensureDosDevicesLinksCreatesAndKeepsDriveSymlinksIdempotently() {
        val prefix = tempFolder.newFolder("prefix-links")
        NonRootRuntimeBootstrapper.ensureDosDevicesLinks(prefix)

        val cLink = File(prefix, "dosdevices/c:").toPath()
        val zLink = File(prefix, "dosdevices/z:").toPath()
        assertTrue(Files.isSymbolicLink(cLink))
        assertTrue(Files.isSymbolicLink(zLink))
        assertEquals("../drive_c", Files.readSymbolicLink(cLink).toString())
        assertEquals("/", Files.readSymbolicLink(zLink).toString())

        // Second call preserves links without failing.
        NonRootRuntimeBootstrapper.ensureDosDevicesLinks(prefix)
        assertEquals("../drive_c", Files.readSymbolicLink(cLink).toString())
        assertEquals("/", Files.readSymbolicLink(zLink).toString())
    }
}
