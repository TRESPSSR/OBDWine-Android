package io.github.trespssr.vagwine.core

import android.content.Context
import android.system.Os
import io.github.trespssr.vagwine.model.AppSettings
import java.io.File
import java.util.Locale

enum class NsisExtractOutcome {
    INSTALLED_32BIT,
    NOT_NSIS_32BIT_APP,
    EXTRACTION_FAILED,
}

object NsisPackageExtractor {
    private val WIN32_BIN_LINE_REGEX = Regex("(^|[\\s/\\\\=])VCDS-32\\.exe$", RegexOption.IGNORE_CASE)

    val EXCLUDED_NSIS_PATTERNS: List<String> = listOf(
        "VCDS-64.exe",
        "VCDS-ARM.exe",
        "DPInst.EXE",
        "DPInst.exe",
        "DPInst64.exe",
        "DPInst32.exe",
        "RT-USB64.*",
        "RTUS64.*",
        "\$PLUGINSDIR",
        "\$TEMP",
    )

    fun isHelperExecutableName(fileName: String): Boolean {
        val lower = fileName.lowercase(Locale.US)
        return lower == "vcdsloader.exe" || lower == "viiplusloader.exe"
    }

    fun hasWin32TargetInSevenZipListing(listingStdout: String): Boolean =
        listingStdout.lineSequence().any { line ->
            WIN32_BIN_LINE_REGEX.containsMatchIn(line.trim())
        }

    fun finalizeExtractedAppDir(
        appDir: File,
        onLog: (String) -> Unit,
    ): Boolean {
        val win32Bin = NonRootRuntimeBootstrapper.findCaseInsensitive(appDir, "VCDS-32.exe")
        if (win32Bin == null || !win32Bin.isFile) {
            onLog("[installer] ERROR: 32-bit target executable not found after extraction in ${appDir.absolutePath}")
            return false
        }

        // Remove any prior 64-bit/backup binaries (ext4/f2fs is case-sensitive).
        appDir.listFiles()?.forEach { entry ->
            if (entry.isFile && (entry.name.equals("VCDS.exe", ignoreCase = true) || entry.name.equals("VCDS.exeL", ignoreCase = true))) {
                entry.delete()
            }
        }

        val targetExe = File(appDir, "VCDS.exe")
        if (!win32Bin.renameTo(targetExe)) {
            win32Bin.copyTo(targetExe, overwrite = true)
            win32Bin.delete()
        }
        runCatching { Os.chmod(targetExe.absolutePath, 0b111_101_101) }

        cleanupUnusedDriverAndArchFiles(appDir)

        appDir.listFiles()?.forEach { entry ->
            if (entry.isFile && entry.name.endsWith(".exe", ignoreCase = true)) {
                runCatching { Os.chmod(entry.absolutePath, 0b111_101_101) }
            }
        }

        val parsed = PeHeaderParser.parseEntryPage(targetExe)
        val archLabel = if (parsed?.is64Bit == true) "64-bit" else "32-bit"
        onLog("[installer] Prepared ${targetExe.name} ($archLabel, ${targetExe.length()} bytes) in ${appDir.absolutePath}")
        return targetExe.isFile && parsed?.is64Bit == false
    }

    private fun cleanupUnusedDriverAndArchFiles(appDir: File) {
        val exactRemovals = setOf(
            "vcds-64.exe",
            "vcds-arm.exe",
            "dpinst.exe",
            "dpinst64.exe",
            "dpinst32.exe",
            "\$pluginsdir",
            "\$temp",
        )
        appDir.listFiles()?.forEach { entry ->
            val lower = entry.name.lowercase(Locale.US)
            if (lower in exactRemovals || lower.startsWith("rt-usb64.") || lower.startsWith("rtus64.")) {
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
        val rootfs = File(settings.effectiveRootfsPath(context))
        val sevenZipBin = File(rootfs, "usr/lib/p7zip/7z")
        if (!sevenZipBin.isFile) {
            onLog("[installer] 7z binary missing inside ${rootfs.absolutePath}; falling back to Wine installer")
            return NsisExtractOutcome.NOT_NSIS_32BIT_APP
        }

        val listingLines = mutableListOf<String>()
        val listRc = DirectGlibcRuntime.runNativeGlibcCommand(
            context = context,
            settings = settings,
            targetBinary = sevenZipBin,
            nativeArgs = listOf("l", "-ba", installerFile.absolutePath),
            workingDir = installerFile.parentFile,
            onLog = { listingLines.add(it) },
        )
        if (listRc != 0 || !hasWin32TargetInSevenZipListing(listingLines.joinToString("\n"))) {
            onLog("[installer] ${installerFile.name} does not match 32-bit NSIS layout (rc=$listRc); running via Wine")
            return NsisExtractOutcome.NOT_NSIS_32BIT_APP
        }

        val appDir = NonRootRuntimeBootstrapper.resolveVcdsDir(rootfs, settings).apply { mkdirs() }
        onLog("[installer] Extracting 32-bit app files from ${installerFile.name} into ${appDir.absolutePath}...")

        val extractArgs = buildList {
            add("x")
            add("-y")
            add("-o${appDir.absolutePath}")
            EXCLUDED_NSIS_PATTERNS.forEach { add("-xr!$it") }
            add(installerFile.absolutePath)
        }
        val extractRc = DirectGlibcRuntime.runNativeGlibcCommand(
            context = context,
            settings = settings,
            targetBinary = sevenZipBin,
            nativeArgs = extractArgs,
            workingDir = appDir,
            onLog = onLog,
        )
        if (extractRc != 0) {
            onLog("[installer] ERROR: 7z extraction failed with code $extractRc")
            return NsisExtractOutcome.EXTRACTION_FAILED
        }

        return if (finalizeExtractedAppDir(appDir, onLog)) {
            NsisExtractOutcome.INSTALLED_32BIT
        } else {
            NsisExtractOutcome.EXTRACTION_FAILED
        }
    }
}
