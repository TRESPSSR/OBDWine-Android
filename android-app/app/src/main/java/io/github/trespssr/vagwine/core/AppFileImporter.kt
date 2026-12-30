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

enum class ArchiveKind {
    ZIP,
    SEVEN_ZIP,
}

sealed class AppPackageStageResult {
    data class LaunchInstaller(val installerFile: File) : AppPackageStageResult()
    data class ImportedPortableApp(val exeFile: File) : AppPackageStageResult()
    data class ImportedHelper(val exeFile: File) : AppPackageStageResult()
}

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

    internal fun detectArchiveKind(file: File, fileName: String): ArchiveKind? {
        if (file.isFile && file.length() >= 2L) {
            val header = ByteArray(6)
            val read = runCatching {
                FileInputStream(file).use { it.read(header) }
            }.getOrDefault(0)
            if (read >= 2 && header[0] == 0x4D.toByte() && header[1] == 0x5A.toByte()) {
                return null
            }
            if (read >= 4 &&
                header[0] == 0xD0.toByte() &&
                header[1] == 0xCF.toByte() &&
                header[2] == 0x11.toByte() &&
                header[3] == 0xE0.toByte()
            ) {
                return null
            }
            if (read >= 6 &&
                header[0] == 0x37.toByte() &&
                header[1] == 0x7A.toByte() &&
                header[2] == 0xBC.toByte() &&
                header[3] == 0xAF.toByte() &&
                header[4] == 0x27.toByte() &&
                header[5] == 0x1C.toByte()
            ) {
                return ArchiveKind.SEVEN_ZIP
            }
            if (read >= 4 &&
                header[0] == 0x50.toByte() &&
                header[1] == 0x4B.toByte() &&
                (
                    (header[2] == 0x03.toByte() && header[3] == 0x04.toByte()) ||
                        (header[2] == 0x05.toByte() && header[3] == 0x06.toByte()) ||
                        (header[2] == 0x07.toByte() && header[3] == 0x08.toByte())
                    )
            ) {
                return ArchiveKind.ZIP
            }
        }
        val lower = fileName.lowercase(Locale.US)
        return when {
            lower.endsWith(".zip") -> ArchiveKind.ZIP
            lower.endsWith(".7z") || lower.endsWith(".7zip") -> ArchiveKind.SEVEN_ZIP
            else -> null
        }
    }

    suspend fun stageOrImportAppPackage(
        context: Context,
        fileUri: Uri,
        settings: AppSettings,
        onLog: (String) -> Unit,
    ): AppPackageStageResult? = withContext(Dispatchers.IO) {
        val displayName = queryDisplayName(context, fileUri) ?: "App-Installer.exe"
        val lowerDisplay = displayName.lowercase(Locale.US)
        val fallbackName = when {
            lowerDisplay.endsWith(".msi") -> "Installer.msi"
            lowerDisplay.endsWith(".reg") -> "Import.reg"
            else -> "App-Installer.exe"
        }
        val safeName = sanitizeFileName(displayName, fallbackName)
        val archiveStage = File(context.cacheDir, "vagwine-archive-stage").apply {
            deleteRecursively()
            mkdirs()
        }
        val stagedFile = File(archiveStage, safeName)
        return@withContext try {
            val stream = openUriInputStream(context, fileUri)
            if (stream == null) {
                onLog("Failed to read selected file: $displayName")
                null
            } else {
                stream.use { input ->
                    stagedFile.outputStream().use { output -> input.copyTo(output) }
                }
                if (stagedFile.length() == 0L) {
                    onLog("Selected file is empty: $displayName")
                    null
                } else {
                    val archiveKind = detectArchiveKind(stagedFile, safeName)
                    if (archiveKind == null) {
                        val stageDir = File(context.cacheDir, "vcds-installer").apply {
                            deleteRecursively()
                            mkdirs()
                        }
                        val dstFile = File(stageDir, safeName)
                        if (!stagedFile.renameTo(dstFile)) {
                            stagedFile.copyTo(dstFile, overwrite = true)
                            stagedFile.delete()
                        }
                        if (dstFile.name.lowercase(Locale.US).endsWith(".exe")) {
                            runCatching { Os.chmod(dstFile.absolutePath, 0b111_101_101) }
                        }
                        onLog("Staged installer executable: ${dstFile.name} (${dstFile.length()} bytes)")
                        AppPackageStageResult.LaunchInstaller(dstFile)
                    } else {
                        extractAndImportArchive(
                            context = context,
                            settings = settings,
                            stagedArchive = stagedFile,
                            displayName = displayName,
                            safeName = safeName,
                            archiveKind = archiveKind,
                            allowInstaller = true,
                            onLog = onLog,
                        )
                    }
                }
            }
        } catch (t: Throwable) {
            onLog("Failed preparing package ($displayName): ${t.message}")
            null
        } finally {
            archiveStage.deleteRecursively()
        }
    }

    suspend fun stageInstallerExe(
        context: Context,
        fileUri: Uri,
        onLog: (String) -> Unit,
    ): File? = withContext(Dispatchers.IO) {
        val displayName = queryDisplayName(context, fileUri) ?: "VCDS-Installer.exe"
        val lowerDisplay = displayName.lowercase(Locale.US)
        val fallbackName = when {
            lowerDisplay.endsWith(".msi") -> "Installer.msi"
            lowerDisplay.endsWith(".reg") -> "Import.reg"
            else -> "VCDS-Installer.exe"
        }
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

    private fun extractAndImportArchive(
        context: Context,
        settings: AppSettings,
        stagedArchive: File,
        displayName: String,
        safeName: String,
        archiveKind: ArchiveKind,
        allowInstaller: Boolean,
        onLog: (String) -> Unit,
    ): AppPackageStageResult? {
        val engine = RuntimeEngineRegistry.forSettings(settings)
        val prefixDir = engine.winePrefixDir(context, settings)
        val targetDir = engine.appDir(context, settings).apply { mkdirs() }
        val extractRoot = File(stagedArchive.parentFile, "extracted").apply {
            deleteRecursively()
            mkdirs()
        }
        val extractedOk = when (archiveKind) {
            ArchiveKind.ZIP -> extractZipSafely(stagedArchive, extractRoot, onLog)
            ArchiveKind.SEVEN_ZIP -> extract7zSafely(context, settings, stagedArchive, extractRoot, onLog)
        }
        if (!extractedOk) return null

        val appSourceDir = findPrimaryAppRootDir(extractRoot)
        if (appSourceDir != null) {
            val stem = sanitizeDirStem(safeName)
            val portableDir = File(prefixDir, "drive_c/Apps/$stem").apply { mkdirs() }
            val copied = copyLocalTree(appSourceDir, portableDir)
            val resolvedApp = WineRuntimeUtils.findPrimaryExeInDir(portableDir)
            if (copied > 0 && resolvedApp != null) {
                onLog("Extracted $copied app file(s) from $displayName -> ${resolvedApp.absolutePath}")
                return AppPackageStageResult.ImportedPortableApp(resolvedApp)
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
                return null
            }
            onLog("Extracted $copied helper file(s) from $displayName -> ${resolved.name}")
            return AppPackageStageResult.ImportedHelper(resolved)
        }

        if (allowInstaller) {
            val installer = findInstallerInExtractedDir(extractRoot)
            if (installer != null) {
                val fallback = if (installer.name.lowercase(Locale.US).endsWith(".msi")) "Installer.msi" else "Installer.exe"
                val installerName = sanitizeFileName(installer.name, fallback)
                val stageDir = File(context.cacheDir, "vcds-installer").apply {
                    deleteRecursively()
                    mkdirs()
                }
                val stagedInstaller = File(stageDir, installerName)
                installer.copyTo(stagedInstaller, overwrite = true)
                if (stagedInstaller.name.lowercase(Locale.US).endsWith(".exe")) {
                    runCatching { Os.chmod(stagedInstaller.absolutePath, 0b111_101_101) }
                }
                onLog("Extracted installer ${stagedInstaller.name} from $displayName")
                return AppPackageStageResult.LaunchInstaller(stagedInstaller)
            }
        }

        onLog(
            if (allowInstaller) {
                "No installer, helper, or diagnostic executable found inside $displayName"
            } else {
                "No helper or diagnostic executable found inside $displayName"
            },
        )
        return null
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
        val archiveStage = File(context.cacheDir, "vagwine-helper-stage").apply {
            deleteRecursively()
            mkdirs()
        }
        val stagedFile = File(archiveStage, safeName)
        var tmpFile: File? = null
        try {
            val engine = RuntimeEngineRegistry.forSettings(settings)
            val prefixDir = engine.winePrefixDir(context, settings)
            val targetDir = engine.appDir(context, settings).apply { mkdirs() }
            WineRuntimeUtils.restoreOrphanedFtdiBackups(targetDir, onLog)

            openUriInputStream(context, fileUri)?.use { input ->
                stagedFile.outputStream().use { output -> input.copyTo(output) }
            } ?: run {
                onLog("Failed to read selected file: $displayName")
                return@withContext null
            }
            if (stagedFile.length() == 0L) {
                onLog("Selected file is empty: $displayName")
                return@withContext null
            }

            val archiveKind = detectArchiveKind(stagedFile, safeName)
            if (archiveKind != null) {
                return@withContext when (
                    val res = extractAndImportArchive(
                        context = context,
                        settings = settings,
                        stagedArchive = stagedFile,
                        displayName = displayName,
                        safeName = safeName,
                        archiveKind = archiveKind,
                        allowInstaller = false,
                        onLog = onLog,
                    )
                ) {
                    is AppPackageStageResult.ImportedPortableApp -> res.exeFile
                    is AppPackageStageResult.ImportedHelper -> res.exeFile
                    is AppPackageStageResult.LaunchInstaller -> null
                    null -> null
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
            stagedFile.inputStream().use { input ->
                staging.outputStream().use { output -> input.copyTo(output) }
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
            archiveStage.deleteRecursively()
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

    internal sealed class SevenZipListingResult {
        data class Valid(val entries: Int, val totalBytes: Long) : SevenZipListingResult()
        data class Rejected(val reason: String) : SevenZipListingResult()
    }

    internal class SevenZipSltValidator(
        private val maxEntries: Int = MAX_SEVEN_ZIP_ENTRIES,
        private val maxTotalBytes: Long = MAX_SEVEN_ZIP_BYTES,
    ) {
        private var seenSeparator = false
        private var rejection: String? = null
        private var entryCount = 0
        private var totalBytes = 0L

        private var hasEntry = false
        private var path: String? = null
        private var sizeRaw: String? = null
        private var isFolderField = false
        private var attributes = ""
        private var hasSymbolicLink = false

        fun onLine(line: String) {
            if (rejection != null) return
            val trimmed = line.trim()
            if (trimmed.startsWith("ERROR:", ignoreCase = true) ||
                trimmed.startsWith("ERRORS:", ignoreCase = true)
            ) {
                rejection = "7zz archive listing reported an error"
                return
            }
            if (!seenSeparator) {
                if (trimmed == "----------") {
                    seenSeparator = true
                }
                return
            }
            if (trimmed == "----------" || trimmed.isEmpty()) {
                flushEntry()
                return
            }
            val eqIdx = line.indexOf('=')
            if (eqIdx <= 0) return
            val key = line.substring(0, eqIdx).trim()
            val rawVal = line.substring(eqIdx + 1)
            val value = if (rawVal.startsWith(' ')) rawVal.substring(1) else rawVal
            when (key) {
                "Path" -> {
                    hasEntry = true
                    path = value
                }
                "Size" -> {
                    hasEntry = true
                    sizeRaw = value.trim()
                }
                "Folder" -> {
                    hasEntry = true
                    isFolderField = value.trim() == "+"
                }
                "Attributes" -> {
                    hasEntry = true
                    attributes = value
                }
                "Symbolic Link" -> {
                    hasEntry = true
                    hasSymbolicLink = true
                }
            }
        }

        fun finish(): SevenZipListingResult {
            rejection?.let { return SevenZipListingResult.Rejected(it) }
            if (!seenSeparator) {
                return SevenZipListingResult.Rejected("7zz archive listing missing entry separator")
            }
            flushEntry()
            rejection?.let { return SevenZipListingResult.Rejected(it) }
            return SevenZipListingResult.Valid(entries = entryCount, totalBytes = totalBytes)
        }

        private fun flushEntry() {
            if (!hasEntry || rejection != null) return
            val curPath = path
            val curSizeRaw = sizeRaw
            val curFolder = isFolderField
            val curAttrs = attributes
            val curSymlink = hasSymbolicLink

            hasEntry = false
            path = null
            sizeRaw = null
            isFolderField = false
            attributes = ""
            hasSymbolicLink = false

            if (curSymlink || isSymlinkAttributes(curAttrs)) {
                rejection = "Blocked symbolic link inside 7z archive"
                return
            }
            if (curPath.isNullOrBlank() || isUnsafeArchivePath(curPath)) {
                rejection = "Blocked 7z archive with unsafe path"
                return
            }
            entryCount++
            if (entryCount > maxEntries) {
                rejection = "Blocked 7z archive exceeding maximum entry limit ($maxEntries)"
                return
            }
            val isDir = curFolder || isDirectoryAttributes(curAttrs)
            if (!isDir) {
                val size = curSizeRaw?.toLongOrNull()
                if (size == null || size < 0L || size > maxTotalBytes - totalBytes) {
                    rejection = "Blocked 7z archive exceeding maximum extracted size (2 GiB)"
                    return
                }
                totalBytes += size
            }
        }

        private fun isUnsafeArchivePath(rawPath: String): Boolean {
            if (rawPath.contains('\u0000')) return true
            val normalized = rawPath.replace('\\', '/')
            if (normalized.startsWith('/')) return true
            if (normalized.length >= 2 && normalized[0].isLetter() && normalized[1] == ':') return true
            return normalized.split('/').any { it == ".." }
        }

        private fun isSymlinkAttributes(attrs: String): Boolean {
            if (attrs.isBlank()) return false
            val tokens = attrs.trim().split(WHITESPACE_REGEX)
            return tokens.any { tok ->
                (tok.length == 10 && tok[0] == 'l' && tok.substring(1).all { it in POSIX_MODE_CHARS }) ||
                    (tok.length <= 16 && tok.contains('L') && tok.all { it.isUpperCase() || it == '_' || it == '.' })
            }
        }

        private fun isDirectoryAttributes(attrs: String): Boolean {
            if (attrs.isBlank()) return false
            val tokens = attrs.trim().split(WHITESPACE_REGEX)
            return tokens.any { tok ->
                (tok.length == 10 && tok[0] == 'd' && tok.substring(1).all { it in POSIX_MODE_CHARS }) ||
                    (tok.length <= 16 && tok.contains('D') && tok.all { it.isUpperCase() || it == '_' || it == '.' })
            }
        }
    }

    internal fun parse7zSltListing(
        lines: Iterable<String>,
        maxEntries: Int = MAX_SEVEN_ZIP_ENTRIES,
        maxTotalBytes: Long = MAX_SEVEN_ZIP_BYTES,
    ): SevenZipListingResult {
        val validator = SevenZipSltValidator(maxEntries = maxEntries, maxTotalBytes = maxTotalBytes)
        for (line in lines) {
            validator.onLine(line)
        }
        return validator.finish()
    }

    private fun extract7zSafely(
        context: Context,
        settings: AppSettings,
        archive: File,
        destDir: File,
        onLog: (String) -> Unit,
    ): Boolean {
        val maxEntries = MAX_SEVEN_ZIP_ENTRIES
        val maxTotalBytes = MAX_SEVEN_ZIP_BYTES
        val wineDir = BionicRuntimeBootstrapper.wineDir(context, settings)
        val sevenZipBin = File(wineDir, "bin/7zz")
        if (!sevenZipBin.isFile || !sevenZipBin.canExecute()) {
            onLog("7zz binary unavailable; unpack .7z helper archive manually or extract runtime first")
            return false
        }
        val libDir = File(wineDir, "lib").absolutePath
        val sltValidator = SevenZipSltValidator(maxEntries = maxEntries, maxTotalBytes = maxTotalBytes)
        val listPb = ProcessBuilder(listOf(sevenZipBin.absolutePath, "l", "-slt", archive.absolutePath)).apply {
            directory(destDir)
            val existingLd = environment()["LD_LIBRARY_PATH"].orEmpty()
            environment()["LD_LIBRARY_PATH"] = if (existingLd.isBlank()) libDir else "$libDir:$existingLd"
            environment()["LANG"] = "C.UTF-8"
            environment()["LC_ALL"] = "C.UTF-8"
        }
        val listRc = try {
            WineRuntimeUtils.executeProcess(
                pb = listPb,
                timeoutMs = 30_000L,
                onProcessStarted = { NsisPackageExtractor.registerActiveExtractProcess(it) },
            ) { line ->
                sltValidator.onLine(line)
            }
        } finally {
            NsisPackageExtractor.clearActiveExtractProcess()
        }
        if (listRc != 0) {
            onLog("7zz archive listing failed with code $listRc")
            return false
        }
        val listingResult = sltValidator.finish()
        if (listingResult is SevenZipListingResult.Rejected) {
            onLog(listingResult.reason)
            return false
        }
        val pb = ProcessBuilder(
            listOf(sevenZipBin.absolutePath, "x", "-y", "-bb0", "-bso0", "-o${destDir.absolutePath}", archive.absolutePath),
        ).apply {
            directory(destDir)
            val existingLd = environment()["LD_LIBRARY_PATH"].orEmpty()
            environment()["LD_LIBRARY_PATH"] = if (existingLd.isBlank()) libDir else "$libDir:$existingLd"
            environment()["LANG"] = "C.UTF-8"
            environment()["LC_ALL"] = "C.UTF-8"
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
        val destCanon = destDir.canonicalPath
        var extractedFiles = 0
        var extractedBytes = 0L
        for (entry in destDir.walkTopDown()) {
            if (runCatching { Files.isSymbolicLink(entry.toPath()) }.getOrDefault(false)) {
                destDir.deleteRecursively()
                destDir.mkdirs()
                onLog("Blocked symbolic link inside helper archive")
                return false
            }
            if (entry != destDir) {
                val entryCanon = runCatching { entry.canonicalPath }.getOrNull()
                if (entryCanon == null || !entryCanon.startsWith(destCanon + File.separator)) {
                    destDir.deleteRecursively()
                    destDir.mkdirs()
                    onLog("Blocked archive path traversal inside 7z archive")
                    return false
                }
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

    internal fun findInstallerInExtractedDir(extractRoot: File): File? {
        val rootPath = extractRoot.toPath().normalize()
        val excludedTokens = listOf("uninst", "unins0", "dpinst", "vcredist", "vc_redist", "dxsetup", "crash")
        return extractRoot.walkTopDown().maxDepth(3).mapNotNull { file ->
            if (!file.isFile) return@mapNotNull null
            val lower = file.name.lowercase(Locale.US)
            val isMsi = lower.endsWith(".msi")
            val isExe = lower.endsWith(".exe")
            if (!isMsi && !isExe) return@mapNotNull null
            if (excludedTokens.any { lower.contains(it) }) return@mapNotNull null
            if (isExe && PeHeaderParser.parseEntryPage(file) == null) return@mapNotNull null
            val score = when {
                isMsi || lower.contains("setup") || lower.contains("install") -> 2
                WineRuntimeUtils.primaryExeRank(file, extractRoot) > 50 -> 1
                else -> 0
            }
            val depth = runCatching {
                val rel = rootPath.relativize(file.toPath().normalize())
                if (rel.toString().isEmpty()) 0 else rel.nameCount
            }.getOrDefault(Int.MAX_VALUE)
            Triple(file, score, depth)
        }.maxWithOrNull(
            compareBy<Triple<File, Int, Int>> { it.second }
                .thenBy { -it.third }
                .thenBy { it.first.length() },
        )?.first
    }

    internal fun findHelperRootDir(extractRoot: File): File? =
        extractRoot.walkTopDown().maxDepth(3).firstOrNull { dir ->
            dir.isDirectory && dir.listFiles()?.any {
                it.isFile && WineRuntimeUtils.isHelperExeName(it.name)
            } == true
        }

    private fun isStandaloneInstallExeDir(dir: File, exe: File): Boolean {
        val lower = exe.name.lowercase(Locale.US)
        if (!lower.endsWith(".exe") || !lower.contains("install")) return false
        val siblings = dir.listFiles() ?: return true
        val hasSiblingDll = siblings.any {
            it.isFile && it.name.lowercase(Locale.US).endsWith(".dll")
        }
        if (hasSiblingDll) return false
        val hasSiblingAppExe = siblings.any { sibling ->
            sibling.isFile &&
                sibling.name != exe.name &&
                !WineRuntimeUtils.isExcludedFromAppDiscovery(sibling.name) &&
                !sibling.name.lowercase(Locale.US).contains("install") &&
                PeHeaderParser.parseEntryPage(sibling) != null
        }
        return !hasSiblingAppExe
    }

    internal fun findPrimaryAppRootDir(extractRoot: File): File? {
        val rootPath = extractRoot.toPath().normalize()
        return extractRoot.walkTopDown().maxDepth(3).mapNotNull { dir ->
            if (!dir.isDirectory) return@mapNotNull null
            val exe = WineRuntimeUtils.findPrimaryExeInDir(dir) ?: return@mapNotNull null
            if (isStandaloneInstallExeDir(dir, exe)) return@mapNotNull null
            val depth = runCatching {
                val rel = rootPath.relativize(dir.toPath().normalize())
                if (rel.toString().isEmpty()) 0 else rel.nameCount
            }.getOrDefault(Int.MAX_VALUE)
            Triple(dir, WineRuntimeUtils.primaryExeRank(exe, extractRoot), depth)
        }.maxWithOrNull(
            compareBy<Triple<File, Int, Int>> { it.second }.thenByDescending { it.third },
        )?.first
    }

    companion object {
        private const val MAX_SEVEN_ZIP_ENTRIES = 20_000
        private const val MAX_SEVEN_ZIP_BYTES = 2L * 1024L * 1024L * 1024L
        private const val POSIX_MODE_CHARS = "rwxstST-"
        private val WHITESPACE_REGEX = Regex("\\s+")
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
