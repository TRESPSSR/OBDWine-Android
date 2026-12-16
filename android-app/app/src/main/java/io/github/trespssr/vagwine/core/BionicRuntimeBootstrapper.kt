package io.github.trespssr.vagwine.core

import android.content.Context
import android.system.Os
import io.github.trespssr.vagwine.model.AppInstallSummary
import io.github.trespssr.vagwine.model.AppSettings
import io.github.trespssr.vagwine.model.CpuTranslator
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

object BionicRuntimeBootstrapper {
    const val RUNTIME_RELEASE_BASE =
        "https://github.com/TRESPSSR/VagWine-Android/releases/download/runtime-bionic-11.18"
    const val RUNTIME_TAR_NAME = "vagwine-11.18-bionic-arm64ec.tar.xz"
    const val RUNTIME_TAR_URL = "$RUNTIME_RELEASE_BASE/$RUNTIME_TAR_NAME"
    const val RUNTIME_SHA_URL = "$RUNTIME_TAR_URL.sha256"

    fun wineDir(context: Context, settings: AppSettings): File =
        File(settings.effectiveBionicWineDir(context))

    fun winePrefixDir(context: Context, settings: AppSettings): File =
        File(settings.effectiveBionicPrefixDir(context))

    fun tmpDir(context: Context): File =
        File(context.filesDir, "wine-tmp").apply { mkdirs() }

    fun resolveWineBinary(wineDir: File): File = File(wineDir, "bin/wine")

    fun resolveWineserverBinary(wineDir: File): File = File(wineDir, "bin/wineserver")

    fun resolveVcdsDir(context: Context, settings: AppSettings): File {
        val rossRoot = File(winePrefixDir(context, settings), "drive_c/Ross-Tech")
        val defaultDir = File(rossRoot, "VCDS")
        if (!rossRoot.isDirectory) return defaultDir

        val candidates = rossRoot.listFiles()
            ?.filter { it.isDirectory && NonRootRuntimeBootstrapper.hasVcdsExe(it) }
            .orEmpty()
        if (candidates.isEmpty()) return defaultDir

        return candidates.maxByOrNull { dir ->
            val primary = NonRootRuntimeBootstrapper.findCaseInsensitive(dir, "VCDS.exe")
            val backup = NonRootRuntimeBootstrapper.findCaseInsensitive(dir, "VCDS.exeL")
            maxOf(primary?.lastModified() ?: 0L, backup?.lastModified() ?: 0L)
        } ?: defaultDir
    }

    fun isRuntimeReady(context: Context, settings: AppSettings): Boolean {
        val wDir = wineDir(context, settings)
        val wineBin = resolveWineBinary(wDir)
        val serverBin = resolveWineserverBinary(wDir)
        val peDir = File(wDir, "lib/wine/aarch64-windows")
        val wowboxDll = File(peDir, CpuTranslator.WOWBOX64.hoDll32)
        val fex64Dll = File(peDir, CpuTranslator.WOWBOX64.hoDll64)
        return wineBin.isFile &&
            wineBin.canExecute() &&
            serverBin.isFile &&
            serverBin.canExecute() &&
            wowboxDll.isFile &&
            fex64Dll.isFile
    }

    fun hasEmulatorDll(context: Context, settings: AppSettings, dllName: String): Boolean =
        File(wineDir(context, settings), "lib/wine/aarch64-windows/$dllName").isFile

    fun inspectInstall(context: Context, settings: AppSettings): AppInstallSummary {
        if (!isRuntimeReady(context, settings)) {
            return AppInstallSummary(rootfsPresent = false)
        }
        val prefixDir = winePrefixDir(context, settings)
        val appDirFile = resolveVcdsDir(context, settings)
        val hidHelperDirs = listOf(
            File(prefixDir, "drive_c/Program Files (x86)/VIIPlusLoader"),
            File(prefixDir, "drive_c/Program Files/VIIPlusLoader"),
            File(prefixDir, "drive_c/VIIPlusLoader"),
            appDirFile,
        )
        val primaryExeFile = NonRootRuntimeBootstrapper.findCaseInsensitive(appDirFile, "VCDS.exe")
        val backupExeFile = NonRootRuntimeBootstrapper.findCaseInsensitive(appDirFile, "VCDS.exeL")
        val parsedExe = (primaryExeFile ?: backupExeFile)?.let { PeHeaderParser.parseEntryPage(it) }
        val installerFile = appDirFile.listFiles()?.firstOrNull { file ->
            file.isFile &&
                file.name.endsWith(".exe", ignoreCase = true) &&
                file.name.contains("installer", ignoreCase = true)
        }
        return AppInstallSummary(
            rootfsPresent = true,
            appDir = appDirFile.absolutePath,
            hasPrimaryExe = primaryExeFile != null,
            hasBackupExe = backupExeFile != null,
            hasSerialHelper = NonRootRuntimeBootstrapper.findCaseInsensitive(appDirFile, "VCDSLoader.exe") != null,
            hasHidHelper = hidHelperDirs.any {
                NonRootRuntimeBootstrapper.findCaseInsensitive(it, "VIIPlusLoader.exe") != null
            },
            primaryExeIs64Bit = parsedExe?.is64Bit ?: false,
            bundledInstallerPath = installerFile?.absolutePath ?: "",
        )
    }

    fun extractShims(context: Context, wineDir: File) {
        NonRootRuntimeBootstrapper.extractShimsToDir(context, File(wineDir, "vagwine-shims"))
    }

    suspend fun bootstrapFromNetwork(
        context: Context,
        settings: AppSettings,
        onProgress: (String) -> Unit,
        onLog: (String) -> Unit,
    ): Boolean = withContext(Dispatchers.IO) {
        val dlCache = File(context.filesDir, "dl-cache").apply { mkdirs() }
        val wDir = wineDir(context, settings).apply { mkdirs() }
        val tarFile = File(dlCache, RUNTIME_TAR_NAME)

        try {
            onProgress("Downloading Wine 11.18 Bionic checksum...")
            val shaText = NonRootRuntimeBootstrapper.downloadText(RUNTIME_SHA_URL)
            val expectedSha = parseSha256FromText(shaText, RUNTIME_TAR_NAME)
                ?: error("Could not parse SHA-256 from $RUNTIME_SHA_URL")

            val cachedMatches = tarFile.isFile &&
                NonRootRuntimeBootstrapper.sha256File(tarFile).equals(expectedSha, ignoreCase = true)
            if (!cachedMatches) {
                onProgress("Downloading Wine 11.18 Bionic ARM64EC...")
                onLog("[bionic] Downloading $RUNTIME_TAR_URL")
                val tmp = File(dlCache, "$RUNTIME_TAR_NAME.part")
                tmp.delete()
                NonRootRuntimeBootstrapper.downloadFile(RUNTIME_TAR_URL, tmp)
                val actualSha = NonRootRuntimeBootstrapper.sha256File(tmp)
                if (!actualSha.equals(expectedSha, ignoreCase = true)) {
                    tmp.delete()
                    error("SHA-256 mismatch for $RUNTIME_TAR_NAME (got $actualSha, expected $expectedSha)")
                }
                tmp.renameTo(tarFile)
            }
            onLog("[bionic] Verified SHA-256: $expectedSha")

            onProgress("Extracting Wine 11.18 Bionic runtime...")
            NonRootRuntimeBootstrapper.extractTarArchive(
                archiveFile = tarFile,
                destRoot = wDir,
                stripComponents = 0,
                forceExecDirs = true,
            )
            extractShims(context, wDir)

            if (!isRuntimeReady(context, settings)) {
                error("Extracted Bionic bundle is missing bin/wine or CPU emulator DLLs")
            }

            onProgress("Initializing Wine 11.18 prefix...")
            initializeWinePrefix(context, settings, onLog)
            onProgress("Ready")
            onLog("[bionic] Native Bionic ARM64EC Wine 11.18 runtime ready")
            true
        } catch (t: Throwable) {
            onLog("[bionic] Setup failed: ${t.message}")
            onProgress("Failed: ${t.message}")
            false
        }
    }

    suspend fun importArchive(
        context: Context,
        archiveFile: File,
        settings: AppSettings,
        onLog: (String) -> Unit,
    ): Boolean = withContext(Dispatchers.IO) {
        val wDir = wineDir(context, settings).apply { mkdirs() }
        try {
            onLog("[bionic] Extracting ${archiveFile.name} into ${wDir.absolutePath}...")
            NonRootRuntimeBootstrapper.extractTarArchive(
                archiveFile = archiveFile,
                destRoot = wDir,
                stripComponents = 0,
                forceExecDirs = true,
            )
            extractShims(context, wDir)
            if (!isRuntimeReady(context, settings)) {
                onLog("[bionic] ERROR: Archive does not contain bin/wine + wowbox64.dll/libarm64ecfex.dll")
                return@withContext false
            }
            initializeWinePrefix(context, settings, onLog)
            onLog("[bionic] Imported Bionic Wine 11.18 runtime from archive")
            true
        } catch (t: Throwable) {
            onLog("[bionic] Archive import failed: ${t.message}")
            false
        }
    }

    internal fun parseSha256FromText(content: String, targetName: String): String? {
        val hexRegex = Regex("\\b([0-9a-fA-F]{64})\\b")
        val lines = content.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        val matchingLine = lines.firstOrNull { it.contains(targetName) } ?: lines.firstOrNull() ?: return null
        return hexRegex.find(matchingLine)?.groupValues?.get(1)?.lowercase()
    }

    private fun initializeWinePrefix(
        context: Context,
        settings: AppSettings,
        onLog: (String) -> Unit,
    ) {
        val prefixDir = winePrefixDir(context, settings).apply { mkdirs() }
        NonRootRuntimeBootstrapper.ensureDosDevicesLinks(prefixDir)

        if (!NonRootRuntimeBootstrapper.isWinePrefixReady(prefixDir)) {
            onLog("[bionic] Running wineboot -i...")
            val bootRc = BionicArm64ecEngine.runWineCommand(
                context = context,
                settings = settings,
                wineArgs = listOf("wineboot", "-i"),
                extraOverrides = "mscoree,mshtml=,winemenubuilder.exe=d",
                timeoutMs = 120_000L,
                onLog = onLog,
            )
            onLog("[bionic] wineboot -i exited with code $bootRc")
        }

        val regCommands = listOf(
            listOf(
                "reg", "add",
                "HKLM\\System\\CurrentControlSet\\Services\\winebus",
                "/v", "DisableUdevd", "/t", "REG_DWORD", "/d", "1", "/f",
            ),
            listOf(
                "reg", "add",
                "HKLM\\System\\CurrentControlSet\\Services\\winebus",
                "/v", "DisableHidraw", "/t", "REG_DWORD", "/d", "0", "/f",
            ),
            listOf(
                "reg", "add",
                "HKCU\\Software\\Wine",
                "/v", "Version", "/t", "REG_SZ", "/d", "win10", "/f",
            ),
            listOf(
                "reg", "add",
                "HKLM\\Software\\Microsoft\\Wow64\\amd64",
                "/ve", "/t", "REG_SZ", "/d", settings.cpuTranslator.hoDll64, "/f",
            ),
        )
        for (cmd in regCommands) {
            BionicArm64ecEngine.runWineCommand(
                context = context,
                settings = settings,
                wineArgs = cmd,
                timeoutMs = 20_000L,
                onLog = onLog,
            )
        }

        NonRootRuntimeBootstrapper.ensureDosDevicesLinks(prefixDir)
        BionicArm64ecEngine.killWineserver(context, settings)
        File(prefixDir, "drive_c/Ross-Tech/VCDS").mkdirs()
        runCatching { Os.chmod(resolveWineBinary(wineDir(context, settings)).absolutePath, 0b111_101_101) }
    }
}
