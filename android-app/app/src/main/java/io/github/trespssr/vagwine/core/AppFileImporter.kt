package io.github.trespssr.vagwine.core

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.system.Os
import io.github.trespssr.vagwine.model.AppSettings
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.nio.charset.Charset
import java.nio.file.Files
import java.util.Locale
import java.util.zip.ZipException
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class AppFileImporter {
    private fun isValidEntryName(rawName: String): Boolean =
        rawName.isNotBlank() &&
            rawName != "." &&
            rawName != ".." &&
            !rawName.contains('/') &&
            !rawName.contains('\\')

    private fun isProtectedUserDataRelPath(relPath: String): Boolean {
        val lower = relPath.lowercase(Locale.US).replace('\\', '/')
        return lower == "vcds.cfg" ||
            lower == "myautoscan.txt" ||
            lower.startsWith("debug/") ||
            lower.startsWith("logs/") ||
            lower.startsWith("scans/") ||
            lower.startsWith("labels/user/")
    }

    private fun copyLocalTree(srcDir: File, dstDir: File, relPrefix: String = ""): Int {
        dstDir.mkdirs()
        var count = 0
        val children = srcDir.listFiles() ?: return 0
        for (child in children) {
            val rawName = child.name
            if (!isValidEntryName(rawName)) continue
            if (runCatching { Files.isSymbolicLink(child.toPath()) }.getOrDefault(false)) {
                continue
            }
            val relPath = if (relPrefix.isEmpty()) rawName else "$relPrefix/$rawName"
            if (child.isDirectory) {
                count += copyLocalTree(child, File(dstDir, rawName), relPath)
            } else if (child.isFile) {
                val outFile = File(dstDir, rawName)
                if (outFile.exists() && isProtectedUserDataRelPath(relPath)) {
                    continue
                }
                val tmpFile = File(dstDir, ".$rawName.vagtmp")
                try {
                    child.inputStream().use { input ->
                        tmpFile.outputStream().use { output -> input.copyTo(output) }
                    }
                    if (!tmpFile.renameTo(outFile)) {
                        tmpFile.copyTo(outFile, overwrite = true)
                        tmpFile.delete()
                    }
                    if (rawName.lowercase(Locale.US).endsWith(".exe")) {
                        runCatching { Os.chmod(outFile.absolutePath, 0b111_101_101) }
                    }
                    count++
                } finally {
                    if (tmpFile.exists()) tmpFile.delete()
                }
            }
        }
        return count
    }

    internal fun sanitizeFileName(displayName: String, fallback: String): String {
        val raw = displayName.substringAfterLast('/').substringAfterLast('\\')
            .replace(Regex("\\p{Cntrl}"), "")
            .trim()
        if (raw.isEmpty() || raw == "." || raw == "..") return fallback
        val cleaned = raw.replace(Regex("[^\\p{L}\\p{N} ._()\\-]"), "_").trim(' ', '.')
        return if (cleaned.isEmpty() || cleaned == "." || cleaned == "..") fallback else cleaned
    }

    suspend fun stageInstallerExe(
        context: Context,
        fileUri: Uri,
        onLog: (String) -> Unit,
    ): File? = withContext(Dispatchers.IO) {
        val displayName = queryDisplayName(context, fileUri) ?: "VCDS-Installer.exe"
        val isMsi = displayName.lowercase(Locale.US).endsWith(".msi")
        val fallbackName = if (isMsi) "Installer.msi" else "VCDS-Installer.exe"
        val safeName = sanitizeFileName(displayName, fallbackName)
        val stageDir = File(context.cacheDir, "vcds-installer").apply {
            deleteRecursively()
            mkdirs()
        }
        val dstFile = File(stageDir, safeName)
        return@withContext try {
            val stream = openUriInputStream(context, fileUri)
            if (stream == null) {
                onLog("Failed to read selected file: $displayName")
                null
            } else {
                stream.use { input ->
                    dstFile.outputStream().use { output -> input.copyTo(output) }
                }
                if (dstFile.length() == 0L) {
                    dstFile.delete()
                    onLog("Selected file is empty: $displayName")
                    null
                } else {
                    runCatching { Os.chmod(dstFile.absolutePath, 0b111_101_101) }
                    onLog("Staged installer executable: ${dstFile.name} (${dstFile.length()} bytes)")
                    dstFile
                }
            }
        } catch (t: Throwable) {
            dstFile.delete()
            onLog("Failed staging installer ($displayName): ${t.message}")
            null
        }
    }

    suspend fun importSingleFileToAppDir(
        context: Context,
        fileUri: Uri,
        settings: AppSettings,
        onLog: (String) -> Unit,
    ): File? = withContext(Dispatchers.IO) {
        val displayName = queryDisplayName(context, fileUri) ?: "Helper.exe"
        val safeName = sanitizeFileName(displayName, "Helper.exe")
        val lower = safeName.lowercase(Locale.US)
        var tmpFile: File? = null
        try {
            val engine = RuntimeEngineRegistry.forSettings(settings)
            val prefixDir = engine.winePrefixDir(context, settings)
            val targetDir = engine.appDir(context, settings).apply { mkdirs() }
            WineRuntimeUtils.restoreOrphanedFtdiBackups(targetDir, onLog)

            if (lower.endsWith(".zip") || lower.endsWith(".7z")) {
                val archiveStage = File(context.cacheDir, "vagwine-helper-stage").apply {
                    deleteRecursively()
                    mkdirs()
                }
                val stagedArchive = File(archiveStage, safeName).also { tmpFile = it }
                try {
                    openUriInputStream(context, fileUri)?.use { input ->
                        stagedArchive.outputStream().use { output -> input.copyTo(output) }
                    } ?: run {
                        onLog("Failed to read selected helper archive: $displayName")
                        return@withContext null
                    }
                    if (stagedArchive.length() == 0L) {
                        onLog("Selected helper archive is empty: $displayName")
                        return@withContext null
                    }
                    val extractRoot = File(archiveStage, "extracted").apply { mkdirs() }
                    val extractedOk = if (lower.endsWith(".zip")) {
                        extractZipSafely(stagedArchive, extractRoot, onLog)
                    } else {
                        extract7zSafely(context, settings, stagedArchive, extractRoot, onLog)
                    }
                    if (!extractedOk) return@withContext null
                    val appSourceDir = findPrimaryAppRootDir(extractRoot)
                    if (appSourceDir != null) {
                        val stem = sanitizeDirStem(safeName)
                        val portableDir = File(prefixDir, "drive_c/Apps/$stem").apply { mkdirs() }
                        val copied = copyLocalTree(appSourceDir, portableDir)
                        val resolvedApp = WineRuntimeUtils.findPrimaryExeInDir(portableDir)
                        if (copied > 0 && resolvedApp != null) {
                            onLog("Extracted $copied app file(s) from $displayName -> ${resolvedApp.absolutePath}")
                            return@withContext resolvedApp
                        }
                    }

                    val helperSourceDir = findHelperRootDir(extractRoot)
                    if (helperSourceDir != null) {
                        val rossDir = resolveHelperTargetDir(context, settings, prefixDir, targetDir)
                        val copied = copyLocalTree(helperSourceDir, rossDir)
                        val resolved = WineRuntimeUtils.findSerialHelperExe(rossDir)
                            ?: WineRuntimeUtils.findHidHelperExe(prefixDir, rossDir)
                            ?: rossDir.listFiles()?.firstOrNull {
                                it.isFile && WineRuntimeUtils.isHelperExeName(it.name)
                            }
                        if (copied == 0 || resolved == null) {
                            onLog("No helper executable found inside $displayName")
                            return@withContext null
                        }
                        onLog("Extracted $copied helper file(s) from $displayName -> ${resolved.name}")
                        return@withContext resolved
                    }

                    onLog("No helper or diagnostic executable found inside $displayName")
                    return@withContext null
                } finally {
                    archiveStage.deleteRecursively()
                }
            }

            val isHelper = WineRuntimeUtils.isHelperExeName(safeName)
            val existingPrimary = WineRuntimeUtils.findPrimaryExeInDir(targetDir)
            val destDir = when {
                isHelper -> resolveHelperTargetDir(context, settings, prefixDir, targetDir)
                lower.endsWith(".exe") && (!lower.startsWith("vcds") ||
                    (existingPrimary != null && !existingPrimary.name.equals(safeName, ignoreCase = true))) -> {
                    File(prefixDir, "drive_c/Apps/${sanitizeDirStem(safeName)}").apply { mkdirs() }
                }
                else -> targetDir
            }
            val dstFile = File(destDir, safeName)
            val staging = File(destDir, ".$safeName.vagtmp").also { tmpFile = it }
            openUriInputStream(context, fileUri)?.use { input ->
                staging.outputStream().use { output -> input.copyTo(output) }
            } ?: run {
                onLog("Failed to read selected file: $displayName")
                return@withContext null
            }
            if (staging.length() == 0L) {
                onLog("Selected file is empty: $displayName")
                return@withContext null
            }
            if (!staging.renameTo(dstFile)) {
                staging.copyTo(dstFile, overwrite = true)
                staging.delete()
            }
            if (lower.endsWith(".exe")) {
                runCatching { Os.chmod(dstFile.absolutePath, 0b111_101_101) }
            }
            onLog("Imported ${dstFile.name} (${dstFile.length()} bytes) into ${destDir.absolutePath}")
            dstFile
        } catch (t: Throwable) {
            onLog("Import failed ($displayName): ${t.message}")
            null
        } finally {
            tmpFile?.let { if (it.exists()) it.delete() }
        }
    }

    private fun resolveHelperTargetDir(
        context: Context,
        settings: AppSettings,
        prefixDir: File,
        targetDir: File,
    ): File {
        val rossRootCanon = runCatching { File(prefixDir, "drive_c/Ross-Tech").canonicalPath }.getOrNull()
        val targetCanon = runCatching { targetDir.canonicalPath }.getOrNull()
        return if (rossRootCanon != null && targetCanon != null &&
            targetCanon.startsWith(rossRootCanon + File.separator)
        ) {
            targetDir
        } else {
            BionicRuntimeBootstrapper.resolveRossTechAppDir(context, settings).apply { mkdirs() }
        }
    }

    private fun scoreDecodedZipName(name: String): Int {
        var score = 0
        var prevWasLowerCyrillic = false
        for (c in name) {
            val code = c.code
            val isRussianLower = c in '\u0430'..'\u044F' || c == '\u0451'
            val isRussianUpper = c in '\u0410'..'\u042F' || c == '\u0401'
            score += when {
                code in 0x20..0x7E -> 0
                isRussianLower -> 3
                isRussianUpper -> if (prevWasLowerCyrillic) -3 else 2
                c in '\u0400'..'\u04FF' -> -4
                code in 0x2500..0x25FF || c == '\u00A0' || c == '\u00AD' || c == '\uFFFD' ||
                    code < 0x20 || code in 0x7F..0x9F -> -10
                code in 0x00A1..0x00BF || code in 0x2010..0x203F || code in 0x2100..0x22FF -> -5
                code in 0x00C0..0x024F -> 1
                else -> -2
            }
            prevWasLowerCyrillic = isRussianLower
        }
        return score
    }

    private fun rankZipCharsets(archive: File, candidates: List<Charset>): List<Charset> {
        val scored = mutableListOf<Pair<Charset, Int>>()
        var anyZipFileOpened = false
        for (charset in candidates) {
            try {
                ZipFile(archive, charset).use { zf ->
                    anyZipFileOpened = true
                    val entries = zf.entries()
                    var totalScore = 0
                    var count = 0
                    while (entries.hasMoreElements() && count < 20_000) {
                        val entry = entries.nextElement()
                        totalScore += scoreDecodedZipName(entry.name)
                        count++
                    }
                    scored += charset to totalScore
                }
            } catch (_: IllegalArgumentException) {
                // Candidate charset cannot decode entry names without malformed input errors.
            } catch (_: ZipException) {
                // Some JDK/Android ZipFile implementations throw ZipException on invalid UTF-8 entry names.
                continue
            } catch (_: Throwable) {
                // ZipFile failed to open; fall back to streaming charset ranking below.
                break
            }
        }
        if (!anyZipFileOpened || scored.isEmpty()) {
            for (charset in candidates) {
                try {
                    ZipInputStream(FileInputStream(archive), charset).use { zis ->
                        var totalScore = 0
                        var count = 0
                        while (count < 20_000) {
                            val entry = zis.nextEntry ?: break
                            totalScore += scoreDecodedZipName(entry.name)
                            count++
                            zis.closeEntry()
                        }
                        if (count > 0) scored += charset to totalScore
                    }
                } catch (_: IllegalArgumentException) {
                    // Candidate charset cannot decode entry names.
                } catch (_: Throwable) {
                    break
                }
            }
        }
        if (scored.isEmpty()) return candidates
        return scored.sortedByDescending { it.second }.map { it.first }
    }

    internal fun extractZipSafely(archive: File, destDir: File, onLog: (String) -> Unit): Boolean {
        val candidates = buildList<Charset> {
            add(Charsets.UTF_8)
            listOf("IBM866", "windows-1251", "IBM437").forEach { name ->
                runCatching { Charset.forName(name) }.getOrNull()?.let { add(it) }
            }
        }
        val charsets = rankZipCharsets(archive, candidates)
        var lastErr: IllegalArgumentException? = null
        for ((idx, charset) in charsets.withIndex()) {
            if (idx > 0) {
                destDir.deleteRecursively()
                destDir.mkdirs()
            }
            try {
                return extractZipWithCharset(archive, destDir, charset, onLog)
            } catch (e: IllegalArgumentException) {
                lastErr = e
                onLog("ZIP header decode failed with ${charset.name()}, trying fallback encoding")
            }
        }
        if (lastErr != null) {
            onLog("ZIP archive filename encoding unsupported: ${lastErr.message}")
        }
        return false
    }

    private fun extractZipWithCharset(
        archive: File,
        destDir: File,
        charset: Charset,
        onLog: (String) -> Unit,
    ): Boolean {
        val rootCanon = destDir.canonicalPath
        val buf = ByteArray(16 * 1024)
        val maxEntries = 20_000
        val maxTotalBytes = 2L * 1024L * 1024L * 1024L
        var count = 0
        var totalBytes = 0L
        ZipInputStream(FileInputStream(archive), charset).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                if (count >= maxEntries) {
                    throw SecurityException("ZIP archive exceeds maximum entry limit ($maxEntries)")
                }
                val raw = entry.name.replace('\\', '/')
                if (raw.startsWith("/") || raw.split('/').any { it == ".." } || raw.startsWith("__MACOSX/")) {
                    zis.closeEntry()
                    continue
                }
                val outFile = File(destDir, raw)
                val outCanon = outFile.canonicalPath
                if (outCanon != rootCanon && !outCanon.startsWith(rootCanon + File.separator)) {
                    throw SecurityException("Blocked ZIP path traversal: ${entry.name}")
                }
                if (entry.isDirectory) {
                    outFile.mkdirs()
                } else {
                    outFile.parentFile?.mkdirs()
                    outFile.outputStream().use { os ->
                        var n: Int
                        while (zis.read(buf).also { n = it } > 0) {
                            totalBytes += n
                            if (totalBytes > maxTotalBytes) {
                                throw SecurityException("ZIP archive exceeds maximum extracted size (2 GiB)")
                            }
                            os.write(buf, 0, n)
                        }
                    }
                    count++
                }
                zis.closeEntry()
            }
        }
        return if (count > 0) true else {
            onLog("ZIP archive contained no extractable files")
            false
        }
    }

    private fun extract7zSafely(
        context: Context,
        settings: AppSettings,
        archive: File,
        destDir: File,
        onLog: (String) -> Unit,
    ): Boolean {
        val maxEntries = 20_000
        val maxTotalBytes = 2L * 1024L * 1024L * 1024L
        val wineDir = BionicRuntimeBootstrapper.wineDir(context, settings)
        val sevenZipBin = File(wineDir, "bin/7zz")
        if (!sevenZipBin.isFile || !sevenZipBin.canExecute()) {
            onLog("7zz binary unavailable; unpack .7z helper archive manually or extract runtime first")
            return false
        }
        val libDir = File(wineDir, "lib").absolutePath
        val sizeRegex = Regex("^\\s*(?:\\d{4}-\\d{2}-\\d{2}\\s+\\d{2}:\\d{2}:\\d{2}\\s+(\\S{5})|([D.RHSA]{5}))\\s+(\\d+)\\b")
        var listLines = 0
        var listedBytes = 0L
        var oversized = false
        val listPb = ProcessBuilder(listOf(sevenZipBin.absolutePath, "l", "-ba", archive.absolutePath)).apply {
            directory(destDir)
            val existingLd = environment()["LD_LIBRARY_PATH"].orEmpty()
            environment()["LD_LIBRARY_PATH"] = if (existingLd.isBlank()) libDir else "$libDir:$existingLd"
        }
        val listRc = try {
            WineRuntimeUtils.executeProcess(
                pb = listPb,
                timeoutMs = 30_000L,
                onProcessStarted = { NsisPackageExtractor.registerActiveExtractProcess(it) },
            ) { line ->
                if (line.isNotBlank()) {
                    listLines++
                    val m = sizeRegex.find(line)
                    if (m != null) {
                        val attr = m.groupValues[1].ifEmpty { m.groupValues[2] }
                        if (!attr.startsWith('D')) {
                            val size = m.groupValues[3].toLongOrNull()
                            if (size == null || size > maxTotalBytes - listedBytes) {
                                oversized = true
                            } else {
                                listedBytes += size
                            }
                        }
                    }
                }
            }
        } finally {
            NsisPackageExtractor.clearActiveExtractProcess()
        }
        if (listRc != 0) {
            onLog("7zz archive listing failed with code $listRc")
            return false
        }
        if (listLines > maxEntries) {
            onLog("Blocked 7z archive exceeding maximum entry limit ($maxEntries)")
            return false
        }
        if (oversized) {
            onLog("Blocked 7z archive exceeding maximum extracted size (2 GiB)")
            return false
        }
        val pb = ProcessBuilder(
            listOf(sevenZipBin.absolutePath, "x", "-y", "-bb0", "-bso0", "-o${destDir.absolutePath}", archive.absolutePath),
        ).apply {
            directory(destDir)
            val existingLd = environment()["LD_LIBRARY_PATH"].orEmpty()
            environment()["LD_LIBRARY_PATH"] = if (existingLd.isBlank()) libDir else "$libDir:$existingLd"
        }
        val rc = try {
            WineRuntimeUtils.executeProcess(
                pb = pb,
                timeoutMs = 60_000L,
                onProcessStarted = { NsisPackageExtractor.registerActiveExtractProcess(it) },
                onLog = onLog,
            )
        } finally {
            NsisPackageExtractor.clearActiveExtractProcess()
        }
        if (rc != 0) {
            onLog("7zz helper extraction exited with code $rc")
            return false
        }
        var extractedFiles = 0
        var extractedBytes = 0L
        for (entry in destDir.walkTopDown()) {
            if (runCatching { Files.isSymbolicLink(entry.toPath()) }.getOrDefault(false)) {
                destDir.deleteRecursively()
                destDir.mkdirs()
                onLog("Blocked symbolic link inside helper archive")
                return false
            }
            if (entry.isFile) {
                extractedFiles++
                extractedBytes += entry.length()
                if (extractedFiles > maxEntries || extractedBytes > maxTotalBytes) {
                    destDir.deleteRecursively()
                    destDir.mkdirs()
                    onLog("Blocked 7z archive exceeding safety limit ($maxEntries files / 2 GiB)")
                    return false
                }
            }
        }
        return true
    }

    internal fun findHelperRootDir(extractRoot: File): File? =
        extractRoot.walkTopDown().maxDepth(3).firstOrNull { dir ->
            dir.isDirectory && dir.listFiles()?.any {
                it.isFile && WineRuntimeUtils.isHelperExeName(it.name)
            } == true
        }

    internal fun findPrimaryAppRootDir(extractRoot: File): File? {
        val rootPath = extractRoot.toPath().normalize()
        return extractRoot.walkTopDown().maxDepth(3).mapNotNull { dir ->
            if (!dir.isDirectory) return@mapNotNull null
            val exe = WineRuntimeUtils.findPrimaryExeInDir(dir) ?: return@mapNotNull null
            val depth = runCatching {
                val rel = rootPath.relativize(dir.toPath().normalize())
                if (rel.toString().isEmpty()) 0 else rel.nameCount
            }.getOrDefault(Int.MAX_VALUE)
            Triple(dir, WineRuntimeUtils.primaryExeRank(exe, extractRoot), depth)
        }.maxWithOrNull(
            compareBy<Triple<File, Int, Int>> { it.second }.thenByDescending { it.third },
        )?.first
    }

    internal fun sanitizeDirStem(fileName: String): String {
        val stem = fileName.substringBeforeLast('.', fileName)
            .replace(Regex("\\p{Cntrl}"), "")
        val cleaned = stem.replace(Regex("[^\\p{L}\\p{N} ._()\\-]"), "_").trim(' ', '.')
        val capped = cleaned.take(48).trim(' ', '.')
        return if (capped.isBlank() || capped == "." || capped == "..") "PortableApp" else capped
    }

    suspend fun importRootfsTarball(
        context: Context,
        fileUri: Uri,
        settings: AppSettings,
        onLog: (String) -> Unit,
    ): Boolean = withContext(Dispatchers.IO) {
        val displayName = queryDisplayName(context, fileUri) ?: "runtime-archive.tar.xz"
        val safeName = sanitizeFileName(displayName, "runtime-archive.tar.xz")
        val stageDir = File(context.cacheDir, "vagwine-runtime-import").apply { mkdirs() }
        val stageFile = File(stageDir, safeName)
        stageFile.delete()
        try {
            onLog("Copying archive $displayName to cache...")
            openUriInputStream(context, fileUri)?.use { input ->
                stageFile.outputStream().use { output -> input.copyTo(output) }
            } ?: run {
                onLog("Unable to read selected tarball")
                return@withContext false
            }

            RuntimeEngineRegistry.forSettings(settings).importArchive(
                context = context,
                archiveFile = stageFile,
                settings = settings,
                onLog = onLog,
            )
        } finally {
            stageFile.delete()
        }
    }

    private fun openUriInputStream(context: Context, uri: Uri): InputStream? {
        if (uri.scheme == "file") {
            val path = uri.path ?: return null
            val f = File(path)
            return if (f.isFile && f.canRead()) f.inputStream() else null
        }
        return context.contentResolver.openInputStream(uri)
    }

    private fun queryDisplayName(context: Context, uri: Uri): String? {
        if (uri.scheme == "file") {
            return uri.path?.let { File(it).name }
        }
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) return c.getString(idx)
            }
        }
        return uri.lastPathSegment?.substringAfterLast('/')
    }
}
