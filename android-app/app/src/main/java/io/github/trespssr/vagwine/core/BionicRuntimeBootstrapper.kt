package io.github.trespssr.vagwine.core

import android.content.Context
import android.os.Build
import android.os.StatFs
import android.system.Os
import io.github.trespssr.vagwine.model.AppInstallSummary
import io.github.trespssr.vagwine.model.AppSettings
import java.io.File
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

object BionicRuntimeBootstrapper {
    const val RUNTIME_RELEASE_BASE =
        "https://github.com/TRESPSSR/OBDWine-Android/releases/download/runtime-bionic-11.18-r4"
    const val RUNTIME_TAR_NAME = "vagwine-11.18-bionic-arm64ec.tar.xz"
    const val RUNTIME_TAR_URL = "$RUNTIME_RELEASE_BASE/$RUNTIME_TAR_NAME"
    const val RUNTIME_SHA_URL = "$RUNTIME_TAR_URL.sha256"
    const val RUNTIME_REV_FILE = ".vagwine-runtime-rev"
    const val REQUIRED_RUNTIME_REVISION = "11.18-r4"

    fun wineDir(context: Context, settings: AppSettings): File =
        File(settings.effectiveBionicWineDir(context))

    fun winePrefixDir(context: Context, settings: AppSettings): File =
        File(settings.effectiveBionicPrefixDir(context))

    fun tmpDir(context: Context): File =
        File(context.filesDir, "wine-tmp").apply { mkdirs() }

    fun resolveWineBinary(wineDir: File): File = File(wineDir, "bin/wine")

    fun resolveWineserverBinary(wineDir: File): File = File(wineDir, "bin/wineserver")

    fun resolvePrimaryExe(context: Context, settings: AppSettings): File? {
        val prefixDir = winePrefixDir(context, settings)
        val driveC = File(prefixDir, "drive_c")
        val driveCCanon = runCatching { driveC.canonicalPath }.getOrNull()
        if (settings.customTargetExePath.isNotBlank() && driveCCanon != null) {
            val custom = File(settings.customTargetExePath)
            val customCanon = runCatching { custom.canonicalPath }.getOrNull()
            if (custom.isFile && customCanon != null &&
                customCanon.startsWith(driveCCanon + File.separator)
            ) {
                return custom
            }
        }

        val rossRoot = File(driveC, "Ross-Tech")
        if (rossRoot.isDirectory) {
            val candidates = rossRoot.listFiles()
                ?.filter { it.isDirectory }
                ?.mapNotNull { WineRuntimeUtils.findPrimaryExeInDir(it) }
                .orEmpty()
            if (candidates.isNotEmpty()) {
                return candidates.maxWithOrNull(
                    compareBy<File> { WineRuntimeUtils.primaryExeRank(it, driveC) }
                        .thenBy { it.lastModified() },
                )
            }
            val legacyCandidates = rossRoot.listFiles()
                ?.filter { it.isDirectory && WineRuntimeUtils.hasVcdsExe(it) }
                .orEmpty()
            if (legacyCandidates.isNotEmpty()) {
                val dir = legacyCandidates.maxByOrNull { d ->
                    val primary = WineRuntimeUtils.findCaseInsensitive(d, "VCDS.exe")
                    val backup = WineRuntimeUtils.findCaseInsensitive(d, "VCDS.exeL")
                    maxOf(primary?.lastModified() ?: 0L, backup?.lastModified() ?: 0L)
                }
                if (dir != null) {
                    return WineRuntimeUtils.findCaseInsensitive(dir, "VCDS.exe")
                        ?: WineRuntimeUtils.findCaseInsensitive(dir, "VCDS.exeL")
                }
            }
        }

        return WineRuntimeUtils.discoverInstalledApps(prefixDir).firstOrNull()
    }

    private val PROTECTED_TOP_DIR_NAMES = setOf(
        "drive_c", "program files", "program files (x86)", "windows", "users", "ross-tech", "apps",
    )

    fun resolveRossTechAppDir(context: Context, settings: AppSettings): File {
        val rossRoot = File(winePrefixDir(context, settings), "drive_c/Ross-Tech")
        val defaultDir = File(rossRoot, "VCDS")
        if (!rossRoot.isDirectory) return defaultDir
        val rossCanon = runCatching { rossRoot.canonicalPath }.getOrNull()
        val curParent = resolvePrimaryExe(context, settings)?.parentFile
        val curCanon = curParent?.let { runCatching { it.canonicalPath }.getOrNull() }
        if (curParent != null && rossCanon != null && curCanon != null &&
            curCanon.startsWith(rossCanon + File.separator)
        ) {
            return curParent
        }
        val candidates = rossRoot.listFiles()
            ?.filter { it.isDirectory && WineRuntimeUtils.hasVcdsExe(it) }
            .orEmpty()
        return candidates.maxByOrNull { dir ->
            val primary = WineRuntimeUtils.findCaseInsensitive(dir, "VCDS.exe")
            val backup = WineRuntimeUtils.findCaseInsensitive(dir, "VCDS.exeL")
            maxOf(primary?.lastModified() ?: 0L, backup?.lastModified() ?: 0L, dir.lastModified())
        } ?: defaultDir
    }

    fun resolveVcdsDir(context: Context, settings: AppSettings): File {
        val defaultDir = File(winePrefixDir(context, settings), "drive_c/Ross-Tech/VCDS")
        val parent = resolvePrimaryExe(context, settings)?.parentFile ?: return defaultDir
        return if (parent.name.lowercase(Locale.US) in PROTECTED_TOP_DIR_NAMES) defaultDir else parent
    }

    internal fun hasMatchingRuntimeRevision(wDir: File): Boolean {
        val revFile = File(wDir, RUNTIME_REV_FILE)
        return revFile.isFile &&
            runCatching { revFile.readText(Charsets.UTF_8).trim() == REQUIRED_RUNTIME_REVISION }.getOrDefault(false)
    }

    internal fun areRuntimeBinariesReadyInDir(wDir: File): Boolean {
        val wineBin = resolveWineBinary(wDir)
        val serverBin = resolveWineserverBinary(wDir)
        val sevenZipBin = File(wDir, "bin/7zz")
        val peDir = File(wDir, "lib/wine/aarch64-windows")
        val fex32Dll = File(peDir, FEX_HO_DLL_32)
        val fex64Dll = File(peDir, FEX_HO_DLL_64)
        return wineBin.isFile &&
            wineBin.canExecute() &&
            serverBin.isFile &&
            serverBin.canExecute() &&
            sevenZipBin.isFile &&
            sevenZipBin.canExecute() &&
            fex32Dll.isFile &&
            fex64Dll.isFile &&
            hasMatchingRuntimeRevision(wDir)
    }

    fun areRuntimeBinariesReady(context: Context, settings: AppSettings): Boolean =
        areRuntimeBinariesReadyInDir(wineDir(context, settings))

    private fun atomicSwapRuntimeDir(
        stagingDir: File,
        targetDir: File,
        onLog: (String) -> Unit,
    ) {
        val parentDir = targetDir.parentFile ?: error("Runtime directory has no parent: ${targetDir.absolutePath}")
        val backupDir = File(parentDir, "${targetDir.name}.old")
        if (backupDir.exists()) {
            backupDir.deleteRecursively()
        }
        val hadExisting = targetDir.exists()
        if (hadExisting && !targetDir.renameTo(backupDir)) {
            error("Failed moving existing runtime aside to ${backupDir.name}")
        }
        if (!stagingDir.renameTo(targetDir)) {
            if (hadExisting) {
                val restored = backupDir.renameTo(targetDir)
                onLog("[bionic] Runtime swap failed; rollback restored=$restored")
            }
            error("Failed activating staged runtime at ${targetDir.absolutePath}")
        }
        if (backupDir.exists() && !backupDir.deleteRecursively()) {
            onLog("[bionic] WARNING: Could not fully remove previous runtime backup ${backupDir.name}")
        }
    }

    fun isRuntimeReady(context: Context, settings: AppSettings): Boolean =
        areRuntimeBinariesReady(context, settings) &&
            WineRuntimeUtils.isWinePrefixReady(winePrefixDir(context, settings))

    fun hasEmulatorDll(context: Context, settings: AppSettings, dllName: String): Boolean =
        File(wineDir(context, settings), "lib/wine/aarch64-windows/$dllName").isFile

    fun inspectInstall(context: Context, settings: AppSettings): AppInstallSummary {
        if (!areRuntimeBinariesReady(context, settings)) {
            return AppInstallSummary(rootfsPresent = false)
        }
        val prefixDir = winePrefixDir(context, settings)
        val resolvedExe = resolvePrimaryExe(context, settings)
        val appDirFile = resolvedExe?.parentFile ?: resolveVcdsDir(context, settings)
        val isBackupExe = resolvedExe?.name?.endsWith(".exeL", ignoreCase = true) == true
        val primaryExeFile = if (isBackupExe) {
            WineRuntimeUtils.findCaseInsensitive(appDirFile, "VCDS.exe")
        } else {
            resolvedExe
        }
        val backupExeFile = if (isBackupExe) {
            resolvedExe
        } else {
            WineRuntimeUtils.findCaseInsensitive(appDirFile, "VCDS.exeL")
        }
        val parsedExe = (primaryExeFile ?: backupExeFile)?.let { PeHeaderParser.parseEntryPage(it) }
        val installerFile = appDirFile.listFiles()?.firstOrNull { file ->
            file.isFile &&
                file.name.endsWith(".exe", ignoreCase = true) &&
                file.name.contains("installer", ignoreCase = true)
        }
        val discoveredApps = WineRuntimeUtils.discoverInstalledApps(prefixDir)
            .map { it.absolutePath }
            .take(20)
        return AppInstallSummary(
            rootfsPresent = true,
            appDir = appDirFile.absolutePath,
            hasPrimaryExe = primaryExeFile != null,
            hasBackupExe = backupExeFile != null,
            hasSerialHelper = WineRuntimeUtils.findSerialHelperExe(appDirFile) != null,
            hasHidHelper = WineRuntimeUtils.findHidHelperExe(prefixDir, appDirFile) != null,
            primaryExeIs64Bit = parsedExe?.is64Bit ?: false,
            primaryExeRequiresDotNet = parsedExe?.isDotNet ?: false,
            bundledInstallerPath = installerFile?.absolutePath ?: "",
            primaryExeName = (primaryExeFile ?: backupExeFile)?.name ?: "",
            primaryExePath = (primaryExeFile ?: backupExeFile)?.absolutePath ?: "",
            installedExePaths = discoveredApps,
            hasWineMono = WineMonoManager.isInstalled(context),
            hasJetMdac = JetMdacManager.isInstalledInPrefix(prefixDir),
            hasOpenMvciDriver = MvciDriverInstaller.isInstalledInPrefix(prefixDir),
        )
    }

    fun extractShims(context: Context, wineDir: File) {
        val shimsBase = File(wineDir, "vagwine-shims")
        val stampFile = File(shimsBase, ".vagwine-shims-ver")
        val expectedStamp = WineRuntimeUtils.currentApkAssetStamp(context)
        val rt32 = File(shimsBase, "win32/rt-usb.dll")
        val mvci32 = File(shimsBase, "win32/mvci32.dll")
        val rt64 = File(shimsBase, "win64/rtus64.dll")
        val alreadyFresh = expectedStamp != null &&
            stampFile.isFile &&
            runCatching { stampFile.readText(Charsets.UTF_8).trim() == expectedStamp }.getOrDefault(false) &&
            rt32.isFile &&
            mvci32.isFile &&
            rt64.isFile
        if (alreadyFresh) return
        WineRuntimeUtils.extractShimsToDir(context, shimsBase)
        runCatching {
            shimsBase.mkdirs()
            if (expectedStamp != null) {
                stampFile.writeText(expectedStamp, Charsets.UTF_8)
            } else if (stampFile.exists()) {
                stampFile.delete()
            }
        }
    }

    private fun checkDeviceAndStorage(
        context: Context,
        onProgress: ((String) -> Unit)?,
        onLog: (String) -> Unit,
    ): Boolean {
        if (!Build.SUPPORTED_ABIS.any { it == "arm64-v8a" }) {
            val abis = Build.SUPPORTED_ABIS.joinToString(",")
            onLog("[bionic] ERROR: Requires an arm64-v8a device (found: $abis)")
            onProgress?.invoke("Failed: arm64-v8a CPU required")
            return false
        }
        val freeBytes = runCatching { StatFs(context.filesDir.absolutePath).availableBytes }.getOrDefault(Long.MAX_VALUE)
        val minRequiredBytes = 380L * 1024 * 1024
        if (freeBytes < minRequiredBytes) {
            val freeMb = freeBytes / (1024 * 1024)
            onLog("[bionic] ERROR: Low internal storage (${freeMb} MB free, need at least 380 MB)")
            onProgress?.invoke("Failed: Not enough free storage (${freeMb} MB)")
            return false
        }
        return true
    }

    suspend fun bootstrapFromNetwork(
        context: Context,
        settings: AppSettings,
        onProgress: (String) -> Unit,
        onLog: (String) -> Unit,
    ): Boolean = withContext(Dispatchers.IO) {
        if (!checkDeviceAndStorage(context, onProgress, onLog)) {
            return@withContext false
        }
        val dlCache = File(context.filesDir, "dl-cache").apply { mkdirs() }
        val wDir = wineDir(context, settings)
        val parentDir = wDir.parentFile ?: context.filesDir
        parentDir.mkdirs()
        val stagingDir = File(parentDir, "${wDir.name}.staging")
        val tarFile = File(dlCache, RUNTIME_TAR_NAME)
        val tmpPart = File(dlCache, "$RUNTIME_TAR_NAME.part")

        try {
            stagingDir.deleteRecursively()
            stagingDir.mkdirs()
            val bundledAvailable = runCatching {
                context.assets.open("runtime/$RUNTIME_TAR_NAME").use { true }
            }.getOrDefault(false)

            if (bundledAvailable) {
                onProgress("Extracting Wine 11.18...")
                onLog("[bionic] Streaming bundled offline runtime asset runtime/$RUNTIME_TAR_NAME")
                context.assets.open("runtime/$RUNTIME_TAR_NAME").use { assetStream ->
                    WineRuntimeUtils.extractTarInputStream(
                        rawInput = assetStream,
                        archiveNameHint = RUNTIME_TAR_NAME,
                        destDir = stagingDir,
                        stripComponents = 0,
                        onProgress = { msg -> onProgress(msg) },
                    )
                }
            } else {
                onProgress("Checking runtime checksum...")
                val shaText = WineRuntimeUtils.downloadText(RUNTIME_SHA_URL)
                val expectedSha = parseSha256FromText(shaText, RUNTIME_TAR_NAME)
                    ?: error("Could not parse SHA-256 from $RUNTIME_SHA_URL")

                val cachedMatches = tarFile.isFile &&
                    WineRuntimeUtils.sha256File(tarFile).equals(expectedSha, ignoreCase = true)
                if (!cachedMatches) {
                    onProgress("Downloading Wine 11.18...")
                    onLog("[bionic] Downloading $RUNTIME_TAR_URL")
                    tmpPart.delete()
                    WineRuntimeUtils.downloadFile(RUNTIME_TAR_URL, tmpPart)
                    val actualSha = WineRuntimeUtils.sha256File(tmpPart)
                    if (!actualSha.equals(expectedSha, ignoreCase = true)) {
                        tmpPart.delete()
                        error("SHA-256 mismatch for $RUNTIME_TAR_NAME (got $actualSha, expected $expectedSha)")
                    }
                    tarFile.delete()
                    if (!tmpPart.renameTo(tarFile)) {
                        tmpPart.copyTo(tarFile, overwrite = true)
                        tmpPart.delete()
                    }
                }
                onLog("[bionic] Verified SHA-256: $expectedSha")
                onProgress("Extracting Wine 11.18...")
                WineRuntimeUtils.extractTarArchive(
                    archiveFile = tarFile,
                    destDir = stagingDir,
                    stripComponents = 0,
                    onProgress = { msg -> onProgress(msg) },
                )
            }
            extractShims(context, stagingDir)

            if (!areRuntimeBinariesReadyInDir(stagingDir)) {
                error("Extracted Bionic bundle is missing bin/wine, bin/7zz, FEXCore DLLs, or revision $REQUIRED_RUNTIME_REVISION")
            }

            BionicArm64ecEngine.stopAllProcesses(context, settings)
            atomicSwapRuntimeDir(stagingDir, wDir, onLog)
            WineMonoManager.linkIntoWineDir(context, wDir, onLog)

            onProgress("Preparing Wine prefix...")
            initializeWinePrefix(context, settings, onLog)
            WineRuntimeUtils.cleanupDownloadCache(context, onLog)
            onProgress("Ready")
            onLog("[bionic] Native Bionic ARM64EC Wine 11.18 runtime ready")
            true
        } catch (t: Throwable) {
            onLog("[bionic] Setup failed: ${t.message}")
            onProgress("Failed: ${t.message}")
            false
        } finally {
            if (tmpPart.exists()) tmpPart.delete()
            if (stagingDir.exists()) stagingDir.deleteRecursively()
        }
    }

    suspend fun importArchive(
        context: Context,
        archiveFile: File,
        settings: AppSettings,
        onLog: (String) -> Unit,
    ): Boolean = withContext(Dispatchers.IO) {
        if (!checkDeviceAndStorage(context, onProgress = null, onLog = onLog)) {
            return@withContext false
        }
        val wDir = wineDir(context, settings)
        val parentDir = wDir.parentFile ?: context.filesDir
        parentDir.mkdirs()
        val stagingDir = File(parentDir, "${wDir.name}.staging")
        try {
            stagingDir.deleteRecursively()
            stagingDir.mkdirs()
            onLog("[bionic] Extracting ${archiveFile.name} into staging directory...")
            WineRuntimeUtils.extractTarArchive(
                archiveFile = archiveFile,
                destDir = stagingDir,
                stripComponents = 0,
            )
            extractShims(context, stagingDir)
            if (!areRuntimeBinariesReadyInDir(stagingDir)) {
                onLog("[bionic] ERROR: Archive does not contain bin/wine, bin/7zz, FEXCore DLLs, and required revision $REQUIRED_RUNTIME_REVISION")
                return@withContext false
            }
            BionicArm64ecEngine.stopAllProcesses(context, settings)
            atomicSwapRuntimeDir(stagingDir, wDir, onLog)
            WineMonoManager.linkIntoWineDir(context, wDir, onLog)
            initializeWinePrefix(context, settings, onLog)
            onLog("[bionic] Imported Bionic Wine 11.18 runtime from archive")
            true
        } catch (t: Throwable) {
            onLog("[bionic] Archive import failed: ${t.message}")
            false
        } finally {
            if (stagingDir.exists()) stagingDir.deleteRecursively()
        }
    }

    internal fun parseSha256FromText(content: String, targetName: String): String? {
        val hexRegex = Regex("\\b([0-9a-fA-F]{64})\\b")
        val lines = content.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        val matchingLine = lines.firstOrNull { it.contains(targetName) } ?: lines.firstOrNull() ?: return null
        return hexRegex.find(matchingLine)?.groupValues?.get(1)?.lowercase()
    }

    internal fun ensureWinePrefixInitialized(
        context: Context,
        settings: AppSettings,
        onLog: (String) -> Unit,
    ) {
        initializeWinePrefix(context, settings, onLog)
    }

    private fun initializeWinePrefix(
        context: Context,
        settings: AppSettings,
        onLog: (String) -> Unit,
    ) {
        BionicArm64ecEngine.killWineserver(context, settings)
        val prefixDir = winePrefixDir(context, settings).apply { mkdirs() }
        WineRuntimeUtils.ensureDosDevicesLinks(prefixDir)

        val wasPrefixReady = WineRuntimeUtils.isWinePrefixReady(prefixDir)
        val initStamp = "$FEX_HO_DLL_64|v2"
        val sentinelFile = File(prefixDir, ".vagwine-bionic-init-v2")
        val updateTimestamp = File(prefixDir, ".update-timestamp")
        if (!wasPrefixReady) {
            updateTimestamp.delete()
            sentinelFile.delete()
        }

        val wineInf = File(wineDir(context, settings), "share/wine/wine.inf")
        val needsPrefixUpdate = !wasPrefixReady ||
            (wineInf.isFile && (!updateTimestamp.isFile || wineInf.lastModified() > updateTimestamp.lastModified()))
        var bootRc = 0
        if (needsPrefixUpdate) {
            val initLog: (String) -> Unit = { line -> onLog("[prefix-init] $line") }
            val bootFlag = if (wasPrefixReady) "-u" else "-i"
            onLog("[bionic] Running wineboot $bootFlag...")
            bootRc = BionicArm64ecEngine.runWineCommandWithDebug(
                context = context,
                settings = settings,
                wineArgs = listOf("wineboot", bootFlag),
                extraOverrides = "mscoree,mshtml=;winemenubuilder.exe=d",
                wineDebugOverride = "-all",
                timeoutMs = 120_000L,
                onLog = initLog,
            )
            onLog("[bionic] wineboot $bootFlag exited with code $bootRc")
            if (bootRc == 124) {
                BionicArm64ecEngine.killWineserver(context, settings)
            }
        }

        val alreadyInitialized = sentinelFile.isFile &&
            runCatching { sentinelFile.readText(Charsets.UTF_8).trim() == initStamp }.getOrDefault(false)

        if (!alreadyInitialized) {
            val regFile = File(prefixDir, "vagwine-init.reg")
            val regContent = """
                Windows Registry Editor Version 5.00

                [HKEY_LOCAL_MACHINE\System\CurrentControlSet\Services\winebus]
                "DisableUdevd"=dword:00000001
                "DisableHidraw"=dword:00000000

                [HKEY_CURRENT_USER\Software\Wine]
                "Version"="win10"

                [HKEY_LOCAL_MACHINE\Software\Microsoft\Wow64\amd64]
                @="$FEX_HO_DLL_64"

                [HKEY_LOCAL_MACHINE\Software\Microsoft\Windows NT\CurrentVersion\FontSubstitutes]
                "MS Shell Dlg"="Tahoma"
                "MS Shell Dlg 2"="Tahoma"
            """.trimIndent() + "\n"
            val regRc = try {
                regFile.writeText(regContent, Charsets.UTF_8)
                BionicArm64ecEngine.runWineCommandWithDebug(
                    context = context,
                    settings = settings,
                    wineArgs = listOf("regedit", "/S", regFile.absolutePath),
                    wineDebugOverride = "-all",
                    timeoutMs = 30_000L,
                    onLog = { line -> onLog("[prefix-init] $line") },
                )
            } finally {
                runCatching { regFile.delete() }
            }
            if (regRc == 0) {
                sentinelFile.writeText(initStamp, Charsets.UTF_8)
            } else {
                onLog("[bionic] WARNING: regedit initialization returned code $regRc")
            }
        }

        BionicArm64ecEngine.waitWineserver(context, settings, timeoutMs = 25_000L, onLog = onLog)
        BionicArm64ecEngine.killWineserver(context, settings)
        WineRuntimeUtils.ensureDosDevicesLinks(prefixDir)
        File(prefixDir, "drive_c/Ross-Tech/VCDS").mkdirs()
        val wDir = wineDir(context, settings)
        runCatching {
            Os.chmod(resolveWineBinary(wDir).absolutePath, 0b111_101_101)
            Os.chmod(resolveWineserverBinary(wDir).absolutePath, 0b111_101_101)
        }
        if (!WineRuntimeUtils.isWinePrefixReady(prefixDir)) {
            error("Wine prefix initialization incomplete (missing kernel32.dll or system.reg; wineboot rc=$bootRc)")
        }
        File(prefixDir, ".vagwine-dedup-attempted").delete()
        WineRuntimeUtils.deduplicatePrefixDlls(wDir, prefixDir, onLog)
        File(prefixDir, ".vagwine-dedup-attempted").writeText("1", Charsets.UTF_8)
    }

    const val FEX_HO_DLL_32 = "libwow64fex.dll"
    const val FEX_HO_DLL_64 = "libarm64ecfex.dll"
}
