package io.github.trespssr.vagwine.core

import android.content.Context
import android.system.Os
import io.github.trespssr.vagwine.model.AppSettings
import java.io.File
import java.nio.file.Files
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference

enum class NsisExtractOutcome {
    INSTALLED_32BIT,
    NOT_NSIS_32BIT_APP,
    EXTRACTION_FAILED,
}

object NsisPackageExtractor {
    private val activeExtractProc = AtomicReference<Process?>(null)
    private val WIN32_BIN_LINE_REGEX = Regex(
        "(^|[\\s/\\\\=])VCDS(?:(?:-(?!64\\b|ARM\\b)[A-Za-z0-9]+)|Lite)?(?:-32)?\\.exe$",
        RegexOption.IGNORE_CASE,
    )
    private val SPLIT_32_REGEX = Regex("^(VCDS(?:-[A-Za-z0-9]+)?)-32\\.exe$", RegexOption.IGNORE_CASE)
    private val LOCALIZED_PRIMARY_REGEX = Regex("^VCDS(?:-[A-Za-z0-9]+|Lite)?\\.exe$", RegexOption.IGNORE_CASE)

    fun abortActiveExtraction() {
        activeExtractProc.getAndSet(null)?.let { proc ->
            runCatching { proc.destroyForcibly() }
        }
    }

    internal fun registerActiveExtractProcess(proc: Process) {
        activeExtractProc.set(proc)
    }

    internal fun clearActiveExtractProcess() {
        activeExtractProc.set(null)
    }

    val EXCLUDED_NSIS_PATTERNS: List<String> = listOf(
        "VCDS-64.exe",
        "VCDS-*-64.exe",
        "VCDS-ARM.exe",
        "VCDS-*-ARM.exe",
        "DPInst.EXE",
        "DPInst.exe",
        "DPInst64.exe",
        "DPInst32.exe",
        "RT-USB64.*",
        "RTUS64.*",
        "UnInstall.exe.nsis",
        "uninstall.exe.nsis",
        "\$PLUGINSDIR",
        "\$TEMP",
    )

    fun isHelperExecutableName(fileName: String): Boolean =
        WineRuntimeUtils.isHelperExeName(fileName)

    fun hasWin32TargetInSevenZipListing(listingStdout: String): Boolean =
        listingStdout.lineSequence().any { raw ->
            val line = raw.trim()
            val baseName = line.substringAfterLast(' ').substringAfterLast('/').substringAfterLast('\\')
            if (WineRuntimeUtils.isExcludedFromAppDiscovery(baseName)) {
                return@any false
            }
            val lower = baseName.lowercase(Locale.US)
            if (lower.endsWith("-64.exe") || lower.endsWith("-arm.exe")) {
                return@any false
            }
            WIN32_BIN_LINE_REGEX.containsMatchIn(line)
        }

    fun finalizeExtractedAppDir(
        appDir: File,
        onLog: (String) -> Unit,
    ): Boolean {
        val splitPair = appDir.listFiles()?.firstNotNullOfOrNull { entry ->
            if (!entry.isFile) return@firstNotNullOfOrNull null
            val m = SPLIT_32_REGEX.matchEntire(entry.name) ?: return@firstNotNullOfOrNull null
            val stem = m.groupValues[1]
            if (stem.equals("VCDS-64", ignoreCase = true) || stem.equals("VCDS-ARM", ignoreCase = true)) {
                return@firstNotNullOfOrNull null
            }
            entry to "${stem}.exe"
        }
        val targetExe: File

        if (splitPair != null) {
            val (win32Split, targetName) = splitPair
            targetExe = File(appDir, targetName)
            deleteConflictingPrimaryBinaries(appDir, keep = win32Split, targetBaseName = targetName)
            if (!win32Split.renameTo(targetExe)) {
                win32Split.copyTo(targetExe, overwrite = true)
                win32Split.delete()
            }
        } else {
            val singleArchExe = WineRuntimeUtils.findCaseInsensitive(appDir, "VCDS.exe")
                ?: appDir.listFiles()
                    ?.filter { entry ->
                        entry.isFile &&
                            !WineRuntimeUtils.isExcludedFromAppDiscovery(entry.name) &&
                            LOCALIZED_PRIMARY_REGEX.matches(entry.name)
                    }
                    ?.maxByOrNull { WineRuntimeUtils.primaryExeRank(it) }
            if (singleArchExe == null || !singleArchExe.isFile) {
                onLog("[installer] ERROR: 32-bit target executable not found after extraction in ${appDir.absolutePath}")
                return false
            }
            val parsedSingle = PeHeaderParser.parseEntryPage(singleArchExe)
            if (parsedSingle?.is64Bit != false) {
                onLog("[installer] ERROR: ${singleArchExe.name} is not a valid 32-bit Windows executable")
                return false
            }
            val targetName = if (singleArchExe.name.equals("VCDS.exe", ignoreCase = true)) {
                "VCDS.exe"
            } else {
                singleArchExe.name
            }
            targetExe = File(appDir, targetName)
            deleteConflictingPrimaryBinaries(appDir, keep = singleArchExe, targetBaseName = targetName)
            if (singleArchExe.name != targetExe.name) {
                if (!singleArchExe.renameTo(targetExe)) {
                    singleArchExe.copyTo(targetExe, overwrite = true)
                    singleArchExe.delete()
                }
            }
        }
        runCatching { Os.chmod(targetExe.absolutePath, 0b111_101_101) }

        cleanupUnusedDriverAndArchFiles(appDir)

        appDir.listFiles()?.forEach { entry ->
            if (entry.isFile && entry.name.endsWith(".exe", ignoreCase = true)) {
                runCatching { Os.chmod(entry.absolutePath, 0b111_101_101) }
            }
        }

        val parsed = PeHeaderParser.parseEntryPage(targetExe)
        val archLabel = when (parsed?.is64Bit) {
            true -> "64-bit"
            false -> "32-bit"
            null -> "unknown"
        }
        onLog("[installer] Prepared ${targetExe.name} ($archLabel, ${targetExe.length()} bytes) in ${appDir.absolutePath}")
        return targetExe.isFile && parsed?.is64Bit == false
    }

    private fun deleteConflictingPrimaryBinaries(
        appDir: File,
        keep: File? = null,
        targetBaseName: String = "VCDS.exe",
    ) {
        val keepPath = keep?.absolutePath
        appDir.listFiles()?.forEach { entry ->
            if (!entry.isFile || entry.absolutePath == keepPath) return@forEach
            if (
                entry.name.equals("VCDS.exe", ignoreCase = true) ||
                entry.name.equals("VCDS.exeL", ignoreCase = true) ||
                entry.name.equals("VCDS-32.exe", ignoreCase = true) ||
                entry.name.equals(targetBaseName, ignoreCase = true) ||
                SPLIT_32_REGEX.matches(entry.name)
            ) {
                entry.delete()
            }
        }
    }

    private fun cleanupUnusedDriverAndArchFiles(appDir: File) {
        val exactRemovals = setOf(
            "vcds-64.exe",
            "vcds-arm.exe",
            "dpinst.exe",
            "dpinst64.exe",
            "dpinst32.exe",
            "uninstall.exe.nsis",
            "\$pluginsdir",
            "\$temp",
        )
        appDir.listFiles()?.forEach { entry ->
            val lower = entry.name.lowercase(Locale.US)
            if (lower in exactRemovals ||
                lower.startsWith("rt-usb64.") ||
                lower.startsWith("rtus64.") ||
                (lower.startsWith("vcds-") && (lower.endsWith("-64.exe") || lower.endsWith("-arm.exe")))
            ) {
                if (entry.isDirectory) {
                    entry.deleteRecursively()
                } else {
                    entry.delete()
                }
            }
        }
    }

    fun tryExtractWin32FromNsis(
        context: Context,
        settings: AppSettings,
        installerFile: File,
        onLog: (String) -> Unit,
    ): NsisExtractOutcome {
        val wineDir = BionicRuntimeBootstrapper.wineDir(context, settings)
        val sevenZipBin = File(wineDir, "bin/7zz")
        if (!sevenZipBin.isFile || !sevenZipBin.canExecute()) {
            onLog("[installer] Bundled 7zz binary missing at ${sevenZipBin.absolutePath}; falling back to Wine installer")
            return NsisExtractOutcome.NOT_NSIS_32BIT_APP
        }

        val listingLines = mutableListOf<String>()
        val listPb = ProcessBuilder(listOf(sevenZipBin.absolutePath, "l", "-ba", installerFile.absolutePath)).apply {
            directory(installerFile.parentFile ?: wineDir)
            val libDir = File(wineDir, "lib").absolutePath
            val existingLd = environment()["LD_LIBRARY_PATH"].orEmpty()
            environment()["LD_LIBRARY_PATH"] = if (existingLd.isBlank()) libDir else "$libDir:$existingLd"
        }
        val listRc = try {
            WineRuntimeUtils.executeProcess(
                pb = listPb,
                timeoutMs = 60_000L,
                onProcessStarted = { activeExtractProc.set(it) },
                onLog = { listingLines.add(it) },
            )
        } finally {
            activeExtractProc.set(null)
        }
        if (listRc != 0 || !hasWin32TargetInSevenZipListing(listingLines.joinToString("\n"))) {
            onLog("[installer] ${installerFile.name} does not match 32-bit NSIS layout (rc=$listRc); running via Wine")
            return NsisExtractOutcome.NOT_NSIS_32BIT_APP
        }

        val appDir = BionicRuntimeBootstrapper.resolveRossTechAppDir(context, settings).apply { mkdirs() }
        val stageDir = File(appDir, ".vagwine-nsis-stage")
        stageDir.deleteRecursively()
        stageDir.mkdirs()
        onLog("[installer] Extracting 32-bit app files from ${installerFile.name}...")

        return try {
            val extractArgs = buildList {
                add("x")
                add("-y")
                add("-bb0")
                add("-bso0")
                add("-o${stageDir.absolutePath}")
                EXCLUDED_NSIS_PATTERNS.forEach { add("-xr!$it") }
                add(installerFile.absolutePath)
            }
            val extractPb = ProcessBuilder(listOf(sevenZipBin.absolutePath) + extractArgs).apply {
                directory(stageDir)
                val libDir = File(wineDir, "lib").absolutePath
                val existingLd = environment()["LD_LIBRARY_PATH"].orEmpty()
                environment()["LD_LIBRARY_PATH"] = if (existingLd.isBlank()) libDir else "$libDir:$existingLd"
            }
            val extractRc = WineRuntimeUtils.executeProcess(
                pb = extractPb,
                timeoutMs = 180_000L,
                onProcessStarted = { activeExtractProc.set(it) },
                onLog = onLog,
            )
            activeExtractProc.set(null)
            if (extractRc != 0) {
                onLog("[installer] ERROR: 7zz extraction failed with code $extractRc")
                return NsisExtractOutcome.EXTRACTION_FAILED
            }

            if (hasSymlinkInTree(stageDir)) {
                onLog("[installer] ERROR: Blocked symbolic link inside extracted package")
                return NsisExtractOutcome.EXTRACTION_FAILED
            }

            // Locate 32-bit binary either at stage root or inside a nested subfolder (up to depth 3).
            val sourceRoot = findExtractedBinaryDir(stageDir) ?: run {
                val has64BitOnly = stageDir.walkTopDown().maxDepth(3).any { entry ->
                    entry.isFile &&
                        !WineRuntimeUtils.isExcludedFromAppDiscovery(entry.name) &&
                        LOCALIZED_PRIMARY_REGEX.matches(entry.name) &&
                        PeHeaderParser.parseEntryPage(entry)?.is64Bit == true
                }
                if (has64BitOnly) {
                    onLog("[installer] Package appears to be 64-bit-only; running via Wine installer")
                    return NsisExtractOutcome.NOT_NSIS_32BIT_APP
                }
                onLog("[installer] ERROR: Valid 32-bit executable not found in extracted package")
                return NsisExtractOutcome.EXTRACTION_FAILED
            }
            cleanupUnusedDriverAndArchFiles(sourceRoot)
            WineRuntimeUtils.restoreOrphanedFtdiBackups(appDir, onLog)
            WineRuntimeUtils.clearFtdiBackupMarkers(appDir)
            WineRuntimeUtils.cleanInstalledAppFiles(
                appDir = appDir,
                keepHelpers = true,
                onLog = onLog,
                excludeNames = setOf(stageDir.name),
            )

            mergeDirectoryContents(sourceRoot, appDir)

            if (finalizeExtractedAppDir(appDir, onLog)) {
                NsisExtractOutcome.INSTALLED_32BIT
            } else {
                NsisExtractOutcome.EXTRACTION_FAILED
            }
        } finally {
            activeExtractProc.set(null)
            stageDir.deleteRecursively()
        }
    }

    private fun hasSymlinkInTree(root: File): Boolean =
        root.walkTopDown().any { entry ->
            runCatching { Files.isSymbolicLink(entry.toPath()) }.getOrDefault(false)
        }

    private fun findExtractedBinaryDir(stageDir: File): File? {
        val candidateDirs = linkedSetOf<File>()
        candidateDirs.add(stageDir)
        stageDir.walkTopDown().maxDepth(3).filter { it.isDirectory }.forEach { candidateDirs.add(it) }
        for (dir in candidateDirs) {
            val split32 = dir.listFiles()?.firstOrNull { entry ->
                entry.isFile &&
                    SPLIT_32_REGEX.matches(entry.name) &&
                    PeHeaderParser.parseEntryPage(entry)?.is64Bit == false
            }
            if (split32 != null) return dir
            val plain = WineRuntimeUtils.findCaseInsensitive(dir, "VCDS.exe")
            if (plain != null && plain.isFile && PeHeaderParser.parseEntryPage(plain)?.is64Bit == false) {
                return dir
            }
            val localized = dir.listFiles()?.firstOrNull { entry ->
                entry.isFile &&
                    !WineRuntimeUtils.isExcludedFromAppDiscovery(entry.name) &&
                    LOCALIZED_PRIMARY_REGEX.matches(entry.name) &&
                    PeHeaderParser.parseEntryPage(entry)?.is64Bit == false
            }
            if (localized != null) return dir
        }
        return null
    }

    private fun isProtectedUserRelPath(relPath: String): Boolean {
        val lower = relPath.lowercase(Locale.US).replace('\\', '/')
        return lower == "vcds.cfg" ||
            lower == "myautoscan.txt" ||
            lower.startsWith("debug/") ||
            lower.startsWith("logs/") ||
            lower.startsWith("scans/") ||
            lower.startsWith("labels/user/")
    }

    internal fun mergeDirectoryContents(srcDir: File, dstDir: File, relPrefix: String = "") {
        dstDir.mkdirs()
        srcDir.listFiles()?.forEach { child ->
            if (runCatching { Files.isSymbolicLink(child.toPath()) }.getOrDefault(false)) {
                return@forEach
            }
            val relPath = if (relPrefix.isEmpty()) child.name else "$relPrefix/${child.name}"
            val target = File(dstDir, child.name)
            if (child.isDirectory) {
                mergeDirectoryContents(child, target, relPath)
            } else if (child.isFile) {
                if (target.exists() && isProtectedUserRelPath(relPath)) {
                    return@forEach
                }
                if (!child.renameTo(target)) {
                    val tmp = File(dstDir, ".${child.name}.vagtmp")
                    try {
                        child.copyTo(tmp, overwrite = true)
                        if (!tmp.renameTo(target)) {
                            tmp.copyTo(target, overwrite = true)
                            tmp.delete()
                        }
                        child.delete()
                    } finally {
                        if (tmp.exists()) tmp.delete()
                    }
                }
            }
        }
    }
}
