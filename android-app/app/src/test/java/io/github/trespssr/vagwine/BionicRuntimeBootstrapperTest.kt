package io.github.trespssr.vagwine

import io.github.trespssr.vagwine.core.BionicRuntimeBootstrapper
import io.github.trespssr.vagwine.core.WineRuntimeUtils
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BionicRuntimeBootstrapperTest {
    @Test
    fun `runtime readiness requires matching revision marker`() {
        val tmpDir = Files.createTempDirectory("vagwine-runtime-rev-test").toFile()
        try {
            val binDir = File(tmpDir, "bin").apply { mkdirs() }
            val peDir = File(tmpDir, "lib/wine/aarch64-windows").apply { mkdirs() }
            for (name in listOf("wine", "wineserver", "7zz")) {
                File(binDir, name).apply {
                    writeText("#!/bin/sh\n", Charsets.UTF_8)
                    setExecutable(true)
                }
            }
            File(peDir, BionicRuntimeBootstrapper.FEX_HO_DLL_32).writeText("MZ", Charsets.UTF_8)
            File(peDir, BionicRuntimeBootstrapper.FEX_HO_DLL_64).writeText("MZ", Charsets.UTF_8)

            // Missing marker (beta.3 / v0.2.1 runtime) must report not ready so 1-tap upgrade runs.
            assertFalse(BionicRuntimeBootstrapper.areRuntimeBinariesReadyInDir(tmpDir))

            // Stale markers must also report not ready.
            val revFile = File(tmpDir, BionicRuntimeBootstrapper.RUNTIME_REV_FILE)
            revFile.writeText("11.18-r1\n", Charsets.UTF_8)
            assertFalse(BionicRuntimeBootstrapper.areRuntimeBinariesReadyInDir(tmpDir))
            revFile.writeText("11.18-r2\n", Charsets.UTF_8)
            assertFalse(BionicRuntimeBootstrapper.areRuntimeBinariesReadyInDir(tmpDir))
            revFile.writeText("11.18-r3\n", Charsets.UTF_8)
            assertFalse(BionicRuntimeBootstrapper.areRuntimeBinariesReadyInDir(tmpDir))

            // Exact matching revision marker passes.
            assertEquals("11.18-r4", BionicRuntimeBootstrapper.REQUIRED_RUNTIME_REVISION)
            assertTrue(BionicRuntimeBootstrapper.RUNTIME_RELEASE_BASE.endsWith("runtime-bionic-11.18-r4"))
            revFile.writeText("${BionicRuntimeBootstrapper.REQUIRED_RUNTIME_REVISION}\n", Charsets.UTF_8)
            assertTrue(BionicRuntimeBootstrapper.areRuntimeBinariesReadyInDir(tmpDir))
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun `apk asset stamp distinguishes same-version reinstalls by update time and apk size`() {
        val base = WineRuntimeUtils.buildApkAssetStamp(
            versionCode = 24,
            versionName = "0.3.0-beta.6",
            apkLastUpdateTime = 1_700_000_000_000L,
            apkFileLength = 32_000_000L,
        )
        val same = WineRuntimeUtils.buildApkAssetStamp(
            versionCode = 24,
            versionName = "0.3.0-beta.6",
            apkLastUpdateTime = 1_700_000_000_000L,
            apkFileLength = 32_000_000L,
        )
        val newTime = WineRuntimeUtils.buildApkAssetStamp(
            versionCode = 24,
            versionName = "0.3.0-beta.6",
            apkLastUpdateTime = 1_700_000_001_000L,
            apkFileLength = 32_000_000L,
        )
        val newSize = WineRuntimeUtils.buildApkAssetStamp(
            versionCode = 24,
            versionName = "0.3.0-beta.6",
            apkLastUpdateTime = 1_700_000_000_000L,
            apkFileLength = 32_448_941L,
        )

        assertEquals(base, same)
        assertNotEquals(base, newTime)
        assertNotEquals(base, newSize)
    }
}
