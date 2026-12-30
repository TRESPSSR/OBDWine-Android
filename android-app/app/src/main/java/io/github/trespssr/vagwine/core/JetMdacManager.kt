package io.github.trespssr.vagwine.core

import android.content.Context
import android.os.StatFs
import io.github.trespssr.vagwine.model.AppSettings
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

object JetMdacManager {
    const val MARKER_FILE = ".vagwine-jet-mdac-v2"
    private const val LEGACY_MARKER_FILE = ".vagwine-jet-mdac-v1"
    private const val MIN_FREE_BYTES = 80L * 1024 * 1024

    val DLL_OVERRIDES = listOf(
        "msado15",
        "oledb32",
        "odbccp32",
        "odbc32",
        "mtxdm",
        "msdaps",
        "msdart",
        "msxml3",
    )

    data class PackageSpec(
        val fileName: String,
        val sha256: String,
        val urls: List<String>,
    )

    val JET40_SP8 = PackageSpec(
        fileName = "Jet40SP8_9xNT.exe",
        sha256 = "b060246cd499085a31f15873689d5fa7df817e407c8261a5c71fa6b9f7042560",
        urls = listOf(
            "https://github.com/The412Banner/winlator-contents/releases/download/system-libraries-v1/jet40.exe",
            "https://web.archive.org/web/20210225171713id_/http://download.microsoft.com/download/4/3/9/4393c9ac-e69e-458d-9f6d-2fe191c51469/Jet40SP8_9xNT.exe",
        ),
    )

    val MDAC_28 = PackageSpec(
        fileName = "MDAC_TYP.EXE",
        sha256 = "157ebae46932cb9047b58aa849ac1885e8cbd2f218810cb83e57613b49c679d6",
        urls = listOf(
            "https://github.com/The412Banner/winlator-contents/releases/download/system-libraries-v1/mdac28.EXE",
            "https://web.archive.org/web/20070127061938id_/https://download.microsoft.com/download/4/a/a/4aafff19-9d21-4d35-ae81-02c48dcbbbff/MDAC_TYP.EXE",
        ),
    )

    val MSXML3_SP7 = PackageSpec(
        fileName = "msxml3.msi",
        sha256 = "f9c678f8217e9d4f9647e8a1f6d89a7c26a57b9e9e00d39f7487493dd7b4e36c",
        urls = listOf(
            "https://github.com/The412Banner/winlator-contents/releases/download/system-libraries-v1/msxml3.msi",
        ),
    )

    val VC6_REDIST = PackageSpec(
        fileName = "VC6RedistSetup_deu.exe",
        sha256 = "c2eb91d9c4448d50e46a32fecbcc3b418706d002beab9b5f4981de552098cee7",
        urls = listOf(
            "https://download.microsoft.com/download/vc60pro/Update/2/W9XNT4/EN-US/VC6RedistSetup_deu.exe",
        ),
    )

    private val CORE_VERIFY_DLLS = listOf(
        "msjetoledb40.dll",
        "msjet40.dll",
        "oledb32.dll",
        "msado15.dll",
        "msxml3.dll",
    )

    private val EXTRA_REGSVR_SYSWOW64_DLLS = listOf(
        "msjtes40.dll",
        "msrd2x40.dll",
        "msrd3x40.dll",
        "msrepl40.dll",
        "mswdat10.dll",
        "mswstr10.dll",
        "msltus40.dll",
        "msexcl40.dll",
        "mstext40.dll",
        "msxbde40.dll",
        "mspdox40.dll",
        "msjint40.dll",
        "msjter40.dll",
        "msdadc.dll",
        "msdaenum.dll",
        "msdaer.dll",
        "msdaosp.dll",
        "msdaps.dll",
        "msdasc.dll",
        "msdasql.dll",
        "msdatt.dll",
        "msdaurl.dll",
        "msadce.dll",
        "msadco.dll",
        "msadcs.dll",
        "msadds.dll",
        "msdfmap.dll",
        "msdarem.dll",
        "msjro.dll",
    )

    fun isInstalledInPrefix(prefixDir: File): Boolean {
        if (!File(prefixDir, MARKER_FILE).isFile) return false
        val syswow64 = File(prefixDir, "drive_c/windows/syswow64")
        return CORE_VERIFY_DLLS.all { name ->
            val dll = File(syswow64, name)
            dll.isFile && !Files.isSymbolicLink(dll.toPath())
        }
    }

    fun isInstalled(context: Context, settings: AppSettings): Boolean =
        isInstalledInPrefix(BionicRuntimeBootstrapper.winePrefixDir(context, settings))

    internal fun buildDllOverridesRegContent(): String = buildString {
        append("Windows Registry Editor Version 5.00\r\n\r\n")
        append("[HKEY_CURRENT_USER\\Software\\Wine\\DllOverrides]\r\n")
        for (dll in DLL_OVERRIDES) {
            append("\"$dll\"=\"native,builtin\"\r\n")
        }
    }

    internal fun buildRemoveDllOverridesRegContent(): String = buildString {
        append("Windows Registry Editor Version 5.00\r\n\r\n")
        append("[HKEY_CURRENT_USER\\Software\\Wine\\DllOverrides]\r\n")
        for (dll in DLL_OVERRIDES) {
            append("\"$dll\"=-\r\n")
        }
    }

    internal fun copyFileReplacingSymlink(src: File, dst: File) {
        dst.parentFile?.mkdirs()
        val dstPath = dst.toPath()
        if (Files.isSymbolicLink(dstPath) || dst.exists()) {
            dst.delete()
        }
        Files.copy(src.toPath(), dstPath, StandardCopyOption.REPLACE_EXISTING)
    }

    internal fun mapJetDllTargetName(sourceName: String): String =
        if (sourceName.equals("msjetol1.dll", ignoreCase = true)) {
            "msjetoledb40.dll"
        } else {
            sourceName.lowercase(Locale.US)
        }

    internal fun mapMsxml3TargetName(sourceName: String): String? {
        val lower = sourceName.lowercase(Locale.US)
        return when {
            lower == "msxml3.dll" || lower.startsWith("msxml3.dll.") -> "msxml3.dll"
            lower == "msxml3a.dll" || lower.startsWith("msxml3a.dll.") -> "msxml3a.dll"
            lower == "msxml3r.dll" || lower.startsWith("msxml3r.dll.") -> "msxml3r.dll"
            else -> null
        }
    }

    internal fun resolveRecordedFilesForRemoval(prefixDir: File, recordedLines: List<String>): List<File> {
        val prefixCanon = runCatching { prefixDir.canonicalPath }.getOrNull() ?: return emptyList()
        val boundary = prefixCanon.trimEnd(File.separatorChar) + File.separator
        val result = mutableListOf<File>()
        for (raw in recordedLines) {
            val rel = raw.trim()
            if (rel.isEmpty() || rel.startsWith("/") || rel.startsWith("\\")) continue
            val parts = rel.split('/', '\\')
            if (parts.any { it.isEmpty() || it == "." || it == ".." }) continue
            val candidate = File(prefixDir, rel)
            val parentCanon = runCatching { candidate.parentFile?.canonicalPath }.getOrNull()
                ?: continue
            val fullCanon = parentCanon.trimEnd(File.separatorChar) + File.separator + candidate.name
            if (!fullCanon.startsWith(boundary)) continue
            result += candidate
        }
        return result
    }

    private fun toWindowsZPath(unixPath: String): String =
        "Z:" + unixPath.replace('/', '\\')

    private fun findFileRecursiveCaseInsensitive(dir: File, targetName: String): File? {
        if (!dir.isDirectory) return null
        return dir.walkTopDown().firstOrNull { it.isFile && it.name.equals(targetName, ignoreCase = true) }
    }

    private fun run7zzExtract(sevenZipBin: File, archive: File, destDir: File, onLog: (String) -> Unit): Boolean {
        destDir.mkdirs()
        val pb = ProcessBuilder(
            sevenZipBin.absolutePath,
            "x",
            "-y",
            "-o${destDir.absolutePath}",
            archive.absolutePath,
        ).redirectErrorStream(true)
        val rc = WineRuntimeUtils.executeProcess(
            pb = pb,
            timeoutMs = 120_000L,
            onProcessStarted = null,
            onLog = onLog,
        )
        return rc == 0
    }

    private fun downloadVerified(
        spec: PackageSpec,
        dlCache: File,
        onProgress: (String) -> Unit,
        onLog: (String) -> Unit,
    ): File {
        val target = File(dlCache, spec.fileName)
        if (target.isFile && WineRuntimeUtils.sha256File(target).equals(spec.sha256, ignoreCase = true)) {
            onLog("[jet] Using cached ${spec.fileName} (SHA-256 OK)")
            return target
        }
        val tmpPart = File(dlCache, "${spec.fileName}.part")
        var lastError: String? = null
        for (url in spec.urls) {
            onProgress("Downloading ${spec.fileName}...")
            onLog("[jet] Downloading $url")
            tmpPart.delete()
            val ok = runCatching {
                WineRuntimeUtils.downloadFile(url, tmpPart)
            }.onFailure { err ->
                lastError = err.message
                onLog("[jet] Mirror failed ($url): ${err.message}")
            }.isSuccess
            if (!ok) continue
            val actualSha = WineRuntimeUtils.sha256File(tmpPart)
            if (!actualSha.equals(spec.sha256, ignoreCase = true)) {
                tmpPart.delete()
                lastError = "SHA-256 mismatch for ${spec.fileName} (got $actualSha, expected ${spec.sha256})"
                onLog("[jet] $lastError")
                continue
            }
            target.delete()
            if (!tmpPart.renameTo(target)) {
                tmpPart.copyTo(target, overwrite = true)
                tmpPart.delete()
            }
            onLog("[jet] Verified ${spec.fileName} SHA-256")
            return target
        }
        error(lastError ?: "All download mirrors failed for ${spec.fileName}")
    }

    private fun recordAndCopy(
        src: File,
        dst: File,
        prefixDir: File,
        recorded: MutableSet<String>,
    ) {
        copyFileReplacingSymlink(src, dst)
        val rel = dst.toRelativeString(prefixDir).replace(File.separatorChar, '/')
        if (rel.isNotEmpty() && !rel.startsWith("..")) {
            recorded += rel
        }
    }

    private fun installDllsFromDir(
        srcDir: File,
        prefixDir: File,
        syswow64Dir: File,
        adoDir: File,
        oledbDir: File,
        renameMsJetOl1: Boolean,
        recorded: MutableSet<String>,
    ) {
        val dlls = srcDir.walkTopDown()
            .filter { it.isFile && it.name.endsWith(".dll", ignoreCase = true) }
            .sortedBy { it.name.lowercase(Locale.US) }
            .toList()
        for (dll in dlls) {
            val lower = dll.name.lowercase(Locale.US)
            if (lower == "msadox.dll") continue
            val destName = if (renameMsJetOl1) mapJetDllTargetName(dll.name) else lower
            recordAndCopy(dll, File(syswow64Dir, destName), prefixDir, recorded)
            if (lower.startsWith("msado")) {
                recordAndCopy(dll, File(adoDir, lower), prefixDir, recorded)
            } else if (lower.startsWith("oledb") || lower.startsWith("msda")) {
                recordAndCopy(dll, File(oledbDir, lower), prefixDir, recorded)
            }
        }
    }

    suspend fun install(
        context: Context,
        settings: AppSettings,
        onProgress: (String) -> Unit,
        onLog: (String) -> Unit,
    ): Boolean = withContext(Dispatchers.IO) {
        if (!BionicRuntimeBootstrapper.isRuntimeReady(context, settings)) {
            onLog("[jet] ERROR: Install Wine runtime before adding Jet 4.0 / MDAC 2.8")
            onProgress("Failed: Wine runtime not ready")
            return@withContext false
        }
        val wineDir = BionicRuntimeBootstrapper.wineDir(context, settings)
        val sevenZipBin = File(wineDir, "bin/7zz")
        if (!sevenZipBin.isFile || !sevenZipBin.canExecute()) {
            onLog("[jet] ERROR: Bundled 7zz binary missing at ${sevenZipBin.absolutePath}")
            onProgress("Failed: 7zz missing")
            return@withContext false
        }
        val freeBytes = runCatching { StatFs(context.filesDir.absolutePath).availableBytes }.getOrDefault(Long.MAX_VALUE)
        if (freeBytes < MIN_FREE_BYTES) {
            val freeMb = freeBytes / (1024 * 1024)
            onLog("[jet] ERROR: Low internal storage (${freeMb} MB free, need at least 80 MB)")
            onProgress("Failed: Not enough free storage (${freeMb} MB)")
            return@withContext false
        }

        val dlCache = File(context.filesDir, "dl-cache").apply { mkdirs() }
        val workDir = File(BionicRuntimeBootstrapper.tmpDir(context), "jet-mdac-work-${System.nanoTime()}")
        val prefixDir = BionicRuntimeBootstrapper.winePrefixDir(context, settings)
        val syswow64Dir = File(prefixDir, "drive_c/windows/syswow64").apply { mkdirs() }
        val adoDir = File(prefixDir, "drive_c/Program Files (x86)/Common Files/System/ado").apply { mkdirs() }
        val oledbDir = File(prefixDir, "drive_c/Program Files (x86)/Common Files/System/ole db").apply { mkdirs() }
        val daoDir = File(prefixDir, "drive_c/Program Files (x86)/Common Files/Microsoft Shared/DAO").apply { mkdirs() }
        val downloadedFiles = mutableListOf<File>()

        try {
            val mdacExe = downloadVerified(MDAC_28, dlCache, onProgress, onLog)
            downloadedFiles += mdacExe
            val jetExe = downloadVerified(JET40_SP8, dlCache, onProgress, onLog)
            downloadedFiles += jetExe
            val msxmlMsi = downloadVerified(MSXML3_SP7, dlCache, onProgress, onLog)
            downloadedFiles += msxmlMsi
            val needMfc42 = !File(syswow64Dir, "mfc42.dll").isFile
            val vc6Exe = if (needMfc42) {
                downloadVerified(VC6_REDIST, dlCache, onProgress, onLog).also { downloadedFiles += it }
            } else {
                null
            }

            workDir.mkdirs()
            onProgress("Extracting MDAC 2.8 SP1...")
            val mdacStage = File(workDir, "mdac")
            if (!run7zzExtract(sevenZipBin, mdacExe, mdacStage, onLog)) {
                error("Failed extracting MDAC_TYP.EXE")
            }
            val mdacXpak = findFileRecursiveCaseInsensitive(mdacStage, "mdacxpak.cab")
                ?: error("mdacxpak.cab not found inside MDAC_TYP.EXE")
            val mdacXpakDir = File(workDir, "mdacxpak")
            if (!run7zzExtract(sevenZipBin, mdacXpak, mdacXpakDir, onLog)) {
                error("Failed extracting mdacxpak.cab")
            }
            val jetFilesCab = findFileRecursiveCaseInsensitive(mdacStage, "jetfiles.cab")
            val jetFilesDir = File(workDir, "jetfiles")
            if (jetFilesCab != null) {
                if (!run7zzExtract(sevenZipBin, jetFilesCab, jetFilesDir, onLog)) {
                    error("Failed extracting jetfiles.cab")
                }
            }

            onProgress("Extracting Jet 4.0 SP8...")
            val jetStage = File(workDir, "jet")
            if (!run7zzExtract(sevenZipBin, jetExe, jetStage, onLog)) {
                error("Failed extracting Jet40SP8_9xNT.exe")
            }
            val jetSetupExe = findFileRecursiveCaseInsensitive(jetStage, "jetsetup.exe")
                ?: error("jetsetup.exe not found inside Jet40SP8_9xNT.exe")
            val jetSetupDir = File(workDir, "jetsetup")
            if (!run7zzExtract(sevenZipBin, jetSetupExe, jetSetupDir, onLog)) {
                error("Failed extracting jetsetup.exe")
            }
            val jetSetupCab = findFileRecursiveCaseInsensitive(jetSetupDir, "jetsetup.cab")
                ?: error("jetsetup.cab not found inside jetsetup.exe")
            val jetCabDir = File(workDir, "jetcab")
            if (!run7zzExtract(sevenZipBin, jetSetupCab, jetCabDir, onLog)) {
                error("Failed extracting jetsetup.cab")
            }

            onProgress("Extracting MSXML 3.0 SP7...")
            val msxmlStage = File(workDir, "msxml3")
            if (!run7zzExtract(sevenZipBin, msxmlMsi, msxmlStage, onLog)) {
                error("Failed extracting msxml3.msi")
            }
            var msxmlSearchDir = msxmlStage
            if (msxmlStage.walkTopDown().none { it.isFile && mapMsxml3TargetName(it.name) != null }) {
                val innerCab = msxmlStage.walkTopDown().firstOrNull {
                    it.isFile && it.name.endsWith(".cab", ignoreCase = true)
                } ?: error("msxml3.dll not found inside msxml3.msi")
                msxmlSearchDir = File(workDir, "msxml3cab")
                if (!run7zzExtract(sevenZipBin, innerCab, msxmlSearchDir, onLog)) {
                    error("Failed extracting ${innerCab.name}")
                }
            }

            val vc6CabDir = if (vc6Exe != null) {
                onProgress("Extracting MFC42 (VC6)...")
                val vc6Stage = File(workDir, "vc6")
                if (!run7zzExtract(sevenZipBin, vc6Exe, vc6Stage, onLog)) {
                    error("Failed extracting VC6RedistSetup_deu.exe")
                }
                val vcRedistExe = findFileRecursiveCaseInsensitive(vc6Stage, "vcredist.exe")
                    ?: error("vcredist.exe not found inside VC6RedistSetup_deu.exe")
                File(workDir, "vc6cab").also { out ->
                    if (!run7zzExtract(sevenZipBin, vcRedistExe, out, onLog)) {
                        error("Failed extracting vcredist.exe")
                    }
                }
            } else {
                null
            }

            BionicArm64ecEngine.stopAllProcesses(context, settings)
            val recorded = linkedSetOf<String>()

            // Apply MDAC first, then Jet 4.0 SP8 so SP8 versions win.
            if (jetFilesDir.isDirectory) {
                installDllsFromDir(jetFilesDir, prefixDir, syswow64Dir, adoDir, oledbDir, false, recorded)
            }
            installDllsFromDir(mdacXpakDir, prefixDir, syswow64Dir, adoDir, oledbDir, false, recorded)
            installDllsFromDir(jetCabDir, prefixDir, syswow64Dir, adoDir, oledbDir, true, recorded)

            val daoSrc = findFileRecursiveCaseInsensitive(jetCabDir, "dao360.dll")
            if (daoSrc != null) {
                recordAndCopy(daoSrc, File(daoDir, "dao360.dll"), prefixDir, recorded)
            }

            val msxmlFiles = msxmlSearchDir.walkTopDown()
                .filter { it.isFile && mapMsxml3TargetName(it.name) != null }
                .sortedBy { it.name.lowercase(Locale.US) }
                .toList()
            for (src in msxmlFiles) {
                val targetName = mapMsxml3TargetName(src.name) ?: continue
                recordAndCopy(src, File(syswow64Dir, targetName), prefixDir, recorded)
            }
            val msxml3Dst = File(syswow64Dir, "msxml3.dll")
            if (!msxml3Dst.isFile || Files.isSymbolicLink(msxml3Dst.toPath())) {
                error("msxml3.dll missing after MSXML 3.0 SP7 extraction")
            }

            if (vc6CabDir != null) {
                for (name in listOf("mfc42.dll", "mfc42u.dll")) {
                    val src = findFileRecursiveCaseInsensitive(vc6CabDir, name)
                    if (src != null) {
                        recordAndCopy(src, File(syswow64Dir, name), prefixDir, recorded)
                    }
                }
            }
            onLog("[jet] Installed ${recorded.size} DLL files into prefix")

            onProgress("Registering Jet / OLEDB components...")
            val regFile = File(workDir, "dll-overrides.reg")
            regFile.writeText(buildDllOverridesRegContent(), Charsets.US_ASCII)
            val regRc = BionicArm64ecEngine.runWineCommand(
                context = context,
                settings = settings,
                wineArgs = listOf("regedit", "/S", toWindowsZPath(regFile.absolutePath)),
                timeoutMs = 60_000L,
                onLog = onLog,
            )
            if (regRc != 0) {
                error("regedit DllOverrides failed (rc=$regRc)")
            }

            val coreTargets = listOf(
                "msjetoledb40.dll" to "C:\\windows\\syswow64\\msjetoledb40.dll",
                "msjet40.dll" to "C:\\windows\\syswow64\\msjet40.dll",
                "oledb32.dll" to if (File(oledbDir, "oledb32.dll").isFile) {
                    "C:\\Program Files (x86)\\Common Files\\System\\ole db\\oledb32.dll"
                } else {
                    "C:\\windows\\syswow64\\oledb32.dll"
                },
                "msado15.dll" to if (File(adoDir, "msado15.dll").isFile) {
                    "C:\\Program Files (x86)\\Common Files\\System\\ado\\msado15.dll"
                } else {
                    "C:\\windows\\syswow64\\msado15.dll"
                },
                "msxml3.dll" to "C:\\windows\\syswow64\\msxml3.dll",
            )
            for ((label, winPath) in coreTargets) {
                val rc = BionicArm64ecEngine.runWineCommand(
                    context = context,
                    settings = settings,
                    wineArgs = listOf("C:\\windows\\syswow64\\regsvr32.exe", "/s", winPath),
                    timeoutMs = 45_000L,
                    onLog = onLog,
                )
                onLog("[jet] regsvr32 $label (rc=$rc)")
                if (rc != 0) {
                    error("regsvr32 failed for core DLL $label (rc=$rc)")
                }
            }

            val extraPaths = mutableListOf<String>()
            for (name in EXTRA_REGSVR_SYSWOW64_DLLS) {
                if (File(syswow64Dir, name).isFile) {
                    extraPaths += "C:\\windows\\syswow64\\$name"
                }
            }
            if (File(daoDir, "dao360.dll").isFile) {
                extraPaths += "C:\\Program Files (x86)\\Common Files\\Microsoft Shared\\DAO\\dao360.dll"
            }
            if (extraPaths.isNotEmpty()) {
                val batFile = File(workDir, "regsvr-extras.bat")
                val batText = buildString {
                    append("@echo off\r\n")
                    for (p in extraPaths) {
                        append("C:\\windows\\syswow64\\regsvr32.exe /s \"$p\"\r\n")
                    }
                    append("exit /b 0\r\n")
                }
                batFile.writeText(batText, Charsets.US_ASCII)
                val extraRc = BionicArm64ecEngine.runWineCommand(
                    context = context,
                    settings = settings,
                    wineArgs = listOf("cmd", "/c", toWindowsZPath(batFile.absolutePath)),
                    timeoutMs = 120_000L,
                    onLog = onLog,
                )
                onLog("[jet] Registered ${extraPaths.size} auxiliary OLEDB/Jet DLLs (rc=$extraRc)")
            }

            BionicArm64ecEngine.waitWineserver(context, settings, 15_000L, onLog)
            File(prefixDir, MARKER_FILE).writeText(recorded.joinToString("\n") + "\n", Charsets.UTF_8)
            File(prefixDir, LEGACY_MARKER_FILE).delete()
            downloadedFiles.forEach { it.delete() }
            onLog("[jet] Jet 4.0 SP8 + MDAC 2.8 SP1 + MSXML 3.0 SP7 ready")
            true
        } catch (t: Throwable) {
            onLog("[jet] Install failed: ${t.message}")
            onProgress("Failed: ${t.message}")
            false
        } finally {
            workDir.deleteRecursively()
            dlCache.listFiles()?.filter { it.name.endsWith(".part") }?.forEach { it.delete() }
        }
    }

    suspend fun remove(
        context: Context,
        settings: AppSettings,
        onLog: (String) -> Unit,
    ): Boolean = withContext(Dispatchers.IO) {
        val workDir = File(BionicRuntimeBootstrapper.tmpDir(context), "jet-mdac-remove-${System.nanoTime()}")
        try {
            val prefixDir = BionicRuntimeBootstrapper.winePrefixDir(context, settings)
            val marker = File(prefixDir, MARKER_FILE)
            val legacyMarker = File(prefixDir, LEGACY_MARKER_FILE)
            BionicArm64ecEngine.stopAllProcesses(context, settings)

            val recordedLines = linkedSetOf<String>()
            if (marker.isFile) {
                recordedLines += marker.readLines(Charsets.UTF_8)
            }
            if (legacyMarker.isFile) {
                recordedLines += legacyMarker.readLines(Charsets.UTF_8)
            }
            if (recordedLines.isNotEmpty()) {
                val files = resolveRecordedFilesForRemoval(prefixDir, recordedLines.toList())
                for (f in files) {
                    if (Files.isSymbolicLink(f.toPath()) || f.exists()) {
                        f.delete()
                    }
                }
                onLog("[jet] Removed ${files.size} installed DLL files")
            }
            marker.delete()
            legacyMarker.delete()

            if (BionicRuntimeBootstrapper.isRuntimeReady(context, settings)) {
                workDir.mkdirs()
                val removeReg = File(workDir, "remove-overrides.reg")
                removeReg.writeText(buildRemoveDllOverridesRegContent(), Charsets.US_ASCII)
                val regRc = BionicArm64ecEngine.runWineCommand(
                    context = context,
                    settings = settings,
                    wineArgs = listOf("regedit", "/S", toWindowsZPath(removeReg.absolutePath)),
                    timeoutMs = 30_000L,
                    onLog = onLog,
                )
                onLog("[jet] Cleared DllOverrides (rc=$regRc)")
                BionicArm64ecEngine.killWineserver(context, settings)
                val bootRc = BionicArm64ecEngine.runWineCommand(
                    context = context,
                    settings = settings,
                    wineArgs = listOf("wineboot", "-u"),
                    timeoutMs = 90_000L,
                    onLog = onLog,
                )
                onLog("[jet] Restored Wine builtin DLL links via wineboot -u (rc=$bootRc)")
                BionicArm64ecEngine.waitWineserver(context, settings, 15_000L, onLog)
            }
            true
        } catch (t: Throwable) {
            onLog("[jet] Removal failed: ${t.message}")
            false
        } finally {
            workDir.deleteRecursively()
        }
    }
}
