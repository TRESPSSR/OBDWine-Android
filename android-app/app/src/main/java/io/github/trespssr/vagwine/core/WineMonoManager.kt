package io.github.trespssr.vagwine.core

import android.content.Context
import android.os.StatFs
import android.system.Os
import io.github.trespssr.vagwine.model.AppSettings
import java.io.File
import java.nio.file.Files
import java.nio.file.Paths
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

object WineMonoManager {
    const val MONO_VERSION = "11.3.0"
    const val MONO_ARCHIVE_NAME = "wine-mono-11.3.0-arm64.tar.xz"
    const val MONO_SHA256 = "227cbeef943c71d9bbcbd9d00ea026decbc4ecfb758346f13d2a34a7fd8ecfcf"
    private const val MIN_FREE_BYTES = 220L * 1024 * 1024

    val MONO_URLS = listOf(
        "https://dl.winehq.org/wine/wine-mono/$MONO_VERSION/$MONO_ARCHIVE_NAME",
        "https://github.com/wine-mono/wine-mono/releases/download/wine-mono-$MONO_VERSION/$MONO_ARCHIVE_NAME",
    )

    fun monoInstallDir(filesDir: File): File =
        File(filesDir, "wine-addons/mono/wine-mono-$MONO_VERSION")

    fun isInstalledInDir(monoDir: File): Boolean =
        File(monoDir, "bin/libmono-2.0-x86.dll").isFile &&
            File(monoDir, "bin/libmono-2.0-arm64.dll").isFile

    fun isInstalled(context: Context): Boolean =
        isInstalledInDir(monoInstallDir(context.filesDir))

    fun buildWindowsMonoPath(unixDirPath: String): String =
        "Z:" + unixDirPath.replace('/', '\\')

    fun linkIntoWineDir(monoDir: File, wineDir: File, onLog: (String) -> Unit): Boolean {
        if (!isInstalledInDir(monoDir) || !wineDir.isDirectory) return false
        val monoParent = File(wineDir, "share/wine/mono").apply { mkdirs() }
        val linkFile = File(monoParent, "wine-mono-$MONO_VERSION")
        val linkPath = linkFile.toPath()
        val existingTarget = runCatching { Files.readSymbolicLink(linkPath).toString() }.getOrNull()
        if (existingTarget == monoDir.absolutePath) return true
        return try {
            if (Files.isSymbolicLink(linkPath) || linkFile.exists()) {
                if (linkFile.isDirectory && !Files.isSymbolicLink(linkPath)) {
                    linkFile.deleteRecursively()
                } else {
                    linkFile.delete()
                }
            }
            runCatching {
                Os.symlink(monoDir.absolutePath, linkFile.absolutePath)
            }.getOrElse {
                Files.createSymbolicLink(linkPath, Paths.get(monoDir.absolutePath))
            }
            onLog("[mono] Linked Wine Mono $MONO_VERSION into ${linkFile.absolutePath}")
            true
        } catch (t: Throwable) {
            onLog("[mono] WARNING: Failed linking Wine Mono: ${t.message}")
            false
        }
    }

    fun linkIntoWineDir(context: Context, wineDir: File, onLog: (String) -> Unit): Boolean =
        linkIntoWineDir(monoInstallDir(context.filesDir), wineDir, onLog)

    private fun atomicSwapMonoDir(
        stagingDir: File,
        targetDir: File,
        onLog: (String) -> Unit,
    ) {
        val parentDir = targetDir.parentFile ?: error("Mono directory has no parent: ${targetDir.absolutePath}")
        val backupDir = File(parentDir, "${targetDir.name}.old")
        if (backupDir.exists()) {
            backupDir.deleteRecursively()
        }
        val hadExisting = targetDir.exists()
        if (hadExisting && !targetDir.renameTo(backupDir)) {
            error("Failed moving existing Wine Mono aside to ${backupDir.name}")
        }
        if (!stagingDir.renameTo(targetDir)) {
            if (hadExisting) {
                val restored = backupDir.renameTo(targetDir)
                onLog("[mono] Swap failed; rollback restored=$restored")
            }
            error("Failed activating Wine Mono at ${targetDir.absolutePath}")
        }
        if (backupDir.exists()) {
            backupDir.deleteRecursively()
        }
    }

    suspend fun installMono(
        context: Context,
        settings: AppSettings,
        onProgress: (String) -> Unit,
        onLog: (String) -> Unit,
    ): Boolean = withContext(Dispatchers.IO) {
        if (!BionicRuntimeBootstrapper.isRuntimeReady(context, settings)) {
            onLog("[mono] ERROR: Install Wine runtime before adding Wine Mono")
            onProgress("Failed: Wine runtime not ready")
            return@withContext false
        }
        val freeBytes = runCatching { StatFs(context.filesDir.absolutePath).availableBytes }.getOrDefault(Long.MAX_VALUE)
        if (freeBytes < MIN_FREE_BYTES) {
            val freeMb = freeBytes / (1024 * 1024)
            onLog("[mono] ERROR: Low internal storage (${freeMb} MB free, need at least 220 MB)")
            onProgress("Failed: Not enough free storage (${freeMb} MB)")
            return@withContext false
        }

        val dlCache = File(context.filesDir, "dl-cache").apply { mkdirs() }
        val tarFile = File(dlCache, MONO_ARCHIVE_NAME)
        val tmpPart = File(dlCache, "$MONO_ARCHIVE_NAME.part")
        val monoDir = monoInstallDir(context.filesDir)
        val parentDir = (monoDir.parentFile ?: error("Mono parent missing")).apply { mkdirs() }
        val stagingDir = File(parentDir, "${monoDir.name}.staging")

        try {
            val cachedMatches = tarFile.isFile &&
                WineRuntimeUtils.sha256File(tarFile).equals(MONO_SHA256, ignoreCase = true)
            if (!cachedMatches) {
                var downloaded = false
                var lastError: String? = null
                for (url in MONO_URLS) {
                    onProgress("Downloading Wine Mono $MONO_VERSION...")
                    onLog("[mono] Downloading $url")
                    tmpPart.delete()
                    val ok = runCatching {
                        WineRuntimeUtils.downloadFile(url, tmpPart)
                    }.onFailure { err ->
                        lastError = err.message
                        onLog("[mono] Mirror failed ($url): ${err.message}")
                    }.isSuccess
                    if (!ok) continue
                    val actualSha = WineRuntimeUtils.sha256File(tmpPart)
                    if (!actualSha.equals(MONO_SHA256, ignoreCase = true)) {
                        tmpPart.delete()
                        lastError = "SHA-256 mismatch (got $actualSha, expected $MONO_SHA256)"
                        onLog("[mono] $lastError")
                        continue
                    }
                    tarFile.delete()
                    if (!tmpPart.renameTo(tarFile)) {
                        tmpPart.copyTo(tarFile, overwrite = true)
                        tmpPart.delete()
                    }
                    downloaded = true
                    break
                }
                if (!downloaded) {
                    error(lastError ?: "All Wine Mono download mirrors failed")
                }
            }
            onLog("[mono] Verified SHA-256: $MONO_SHA256")
            stagingDir.deleteRecursively()
            stagingDir.mkdirs()
            onProgress("Extracting Wine Mono $MONO_VERSION...")
            WineRuntimeUtils.extractTarArchive(
                archiveFile = tarFile,
                destDir = stagingDir,
                stripComponents = 1,
                onProgress = onProgress,
            )
            if (!isInstalledInDir(stagingDir)) {
                error("Extracted Wine Mono archive is missing expected x86/arm64 DLLs")
            }

            BionicArm64ecEngine.stopAllProcesses(context, settings)
            atomicSwapMonoDir(stagingDir, monoDir, onLog)
            tarFile.delete()

            val wineDir = BionicRuntimeBootstrapper.wineDir(context, settings)
            linkIntoWineDir(monoDir, wineDir, onLog)

            onProgress("Registering Wine Mono...")
            val zMonoPath = buildWindowsMonoPath(monoDir.absolutePath)
            val regRc = BionicArm64ecEngine.runWineCommand(
                context = context,
                settings = settings,
                wineArgs = listOf(
                    "reg", "add", "HKCU\\Software\\Wine\\Mono",
                    "/v", "RuntimePath", "/d", zMonoPath, "/f",
                ),
                timeoutMs = 60_000L,
                onLog = onLog,
            )
            onLog("[mono] Registered RuntimePath (rc=$regRc)")
            val supportMsi = File(monoDir, "support/winemono-support.msi")
            if (supportMsi.isFile) {
                val msiRc = BionicArm64ecEngine.runWineCommand(
                    context = context,
                    settings = settings,
                    wineArgs = listOf("msiexec", "/i", "$zMonoPath\\support\\winemono-support.msi", "/qn"),
                    timeoutMs = 180_000L,
                    onLog = onLog,
                )
                onLog("[mono] Installed winemono-support.msi (rc=$msiRc)")
            }
            BionicArm64ecEngine.waitWineserver(context, settings, 15_000L, onLog)
            onLog("[mono] Wine Mono $MONO_VERSION ready")
            true
        } catch (t: Throwable) {
            onLog("[mono] Install failed: ${t.message}")
            onProgress("Failed: ${t.message}")
            false
        } finally {
            if (tmpPart.exists()) tmpPart.delete()
            if (stagingDir.exists()) stagingDir.deleteRecursively()
        }
    }

    suspend fun removeMono(
        context: Context,
        settings: AppSettings,
        onLog: (String) -> Unit,
    ): Boolean = withContext(Dispatchers.IO) {
        return@withContext try {
            BionicArm64ecEngine.stopAllProcesses(context, settings)
            if (BionicRuntimeBootstrapper.isRuntimeReady(context, settings)) {
                runCatching {
                    BionicArm64ecEngine.runWineCommand(
                        context = context,
                        settings = settings,
                        wineArgs = listOf("reg", "delete", "HKCU\\Software\\Wine\\Mono", "/v", "RuntimePath", "/f"),
                        timeoutMs = 30_000L,
                        onLog = onLog,
                    )
                }
                BionicArm64ecEngine.killWineserver(context, settings)
            }
            val wineDir = BionicRuntimeBootstrapper.wineDir(context, settings)
            val linkFile = File(wineDir, "share/wine/mono/wine-mono-$MONO_VERSION")
            if (Files.isSymbolicLink(linkFile.toPath()) || linkFile.exists()) {
                linkFile.delete()
            }
            val monoDir = monoInstallDir(context.filesDir)
            if (monoDir.exists()) {
                monoDir.deleteRecursively()
            }
            val cachedArchive = File(context.filesDir, "dl-cache/$MONO_ARCHIVE_NAME")
            if (cachedArchive.exists()) {
                cachedArchive.delete()
            }
            onLog("[mono] Removed Wine Mono $MONO_VERSION")
            true
        } catch (t: Throwable) {
            onLog("[mono] Remove failed: ${t.message}")
            false
        }
    }
}
