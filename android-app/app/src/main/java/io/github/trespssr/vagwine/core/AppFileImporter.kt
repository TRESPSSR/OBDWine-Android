package io.github.trespssr.vagwine.core

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.system.Os
import androidx.documentfile.provider.DocumentFile
import io.github.trespssr.vagwine.model.AppSettings
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.nio.file.Files
import java.util.Locale
import java.util.zip.ZipInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class AppFileImporter {
    suspend fun importAppFolder(
        context: Context,
        treeUri: Uri,
        settings: AppSettings,
        onLog: (String) -> Unit,
    ): Boolean = withContext(Dispatchers.IO) {
        val rootDoc = DocumentFile.fromTreeUri(context, treeUri) ?: run {
            onLog("Unable to open selected folder URI")
            return@withContext false
        }

        val engine = RuntimeEngineRegistry.forSettings(settings)
        val destDir = engine.appDir(context, settings).apply { mkdirs() }
        WineRuntimeUtils.clearFtdiBackupMarkers(destDir)
        try {
            val fileCount = copyDocTreeNonRoot(context, rootDoc, destDir)
            if (fileCount == 0) {
                onLog("Selected folder is empty")
                false
            } else {
                onLog("Imported $fileCount file(s) from ${rootDoc.name ?: "VCDS"} into ${destDir.absolutePath}")
                true
            }
        } catch (t: Throwable) {
            onLog("Import failed: ${t.message}")
            false
        }
    }

    suspend fun importAppFolderFromDir(
        context: Context,
        sourceDir: File,
        settings: AppSettings,
        onLog: (String) -> Unit,
    ): Boolean = withContext(Dispatchers.IO) {
        if (!sourceDir.exists() || !sourceDir.isDirectory || !sourceDir.canRead()) {
            onLog("Cannot read folder: ${sourceDir.absolutePath}")
            return@withContext false
        }
        val engine = RuntimeEngineRegistry.forSettings(settings)
        val destDir = engine.appDir(context, settings).apply { mkdirs() }
        WineRuntimeUtils.clearFtdiBackupMarkers(destDir)

        val srcCanon = runCatching { sourceDir.canonicalPath }.getOrDefault(sourceDir.absolutePath)
        val dstCanon = runCatching { destDir.canonicalPath }.getOrDefault(destDir.absolutePath)
        if (srcCanon == dstCanon ||
            dstCanon.startsWith("$srcCanon/") ||
            srcCanon.startsWith("$dstCanon/")
        ) {
            onLog("Source folder overlaps destination app directory")
            return@withContext false
        }

        try {
            val fileCount = copyLocalTree(sourceDir, destDir)
            if (fileCount == 0) {
                onLog("Selected folder is empty")
                false
            } else {
                onLog("Imported $fileCount file(s) from ${sourceDir.name} into ${destDir.absolutePath}")
                true
            }
        } catch (t: Throwable) {
            onLog("Import failed: ${t.message}")
            false
        }
    }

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

    private fun copyDocTreeNonRoot(
        context: Context,
        doc: DocumentFile,
        dstDir: File,
        relPrefix: String = "",
    ): Int {
        dstDir.mkdirs()
        var count = 0
        for (child in doc.listFiles()) {
            val rawName = child.name ?: continue
            if (!isValidEntryName(rawName)) continue
            val relPath = if (relPrefix.isEmpty()) rawName else "$relPrefix/$rawName"
            if (child.isDirectory) {
                count += copyDocTreeNonRoot(context, child, File(dstDir, rawName), relPath)
            } else if (child.isFile) {
                val outFile = File(dstDir, rawName)
                if (outFile.exists() && isProtectedUserDataRelPath(relPath)) {
                    continue
                }
                val tmpFile = File(dstDir, ".$rawName.vagtmp")
                try {
                    val stream = context.contentResolver.openInputStream(child.uri) ?: continue
                    stream.use { input ->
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

    private fun sanitizeFileName(displayName: String, fallback: String): String {
        val raw = displayName.substringAfterLast('/').substringAfterLast('\\').trim()
        if (raw.isEmpty() || raw == "." || raw == "..") return fallback
        val cleaned = raw.replace(Regex("[^A-Za-z0-9._-]"), "_")
        return if (cleaned.isEmpty() || cleaned == "." || cleaned == "..") fallback else cleaned
    }

    suspend fun stageInstallerExe(
        context: Context,
        fileUri: Uri,
        onLog: (String) -> Unit,
    ): File? = withContext(Dispatchers.IO) {
        val displayName = queryDisplayName(context, fileUri) ?: "VCDS-Installer.exe"
        val safeName = sanitizeFileName(displayName, "VCDS-Installer.exe")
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
            val targetDir = engine.appDir(context, settings).apply { mkdirs() }
            WineRuntimeUtils.clearFtdiBackupMarkers(targetDir)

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
                    val helperSourceDir = findHelperRootDir(extractRoot) ?: extractRoot
                    val copied = copyLocalTree(helperSourceDir, targetDir)
                    val resolved = WineRuntimeUtils.findSerialHelperExe(targetDir)
                        ?: WineRuntimeUtils.findHidHelperExe(engine.winePrefixDir(context, settings), targetDir)
                        ?: targetDir.listFiles()?.firstOrNull {
                            it.isFile && WineRuntimeUtils.isHelperExeName(it.name)
                        }
                    if (copied == 0 || resolved == null) {
                        onLog("No helper executable found inside $displayName")
                        return@withContext null
                    }
                    onLog("Extracted $copied helper file(s) from $displayName -> ${resolved.name}")
                    return@withContext resolved
                } finally {
                    archiveStage.deleteRecursively()
                }
            }

            val dstFile = File(targetDir, safeName)
            val staging = File(targetDir, ".$safeName.vagtmp").also { tmpFile = it }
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
            onLog("Imported ${dstFile.name} (${dstFile.length()} bytes) into ${targetDir.absolutePath}")
            dstFile
        } catch (t: Throwable) {
            onLog("Import failed ($displayName): ${t.message}")
            null
        } finally {
            tmpFile?.let { if (it.exists()) it.delete() }
        }
    }

    private fun extractZipSafely(archive: File, destDir: File, onLog: (String) -> Unit): Boolean {
        val rootCanon = destDir.canonicalPath
        val buf = ByteArray(16 * 1024)
        var count = 0
        ZipInputStream(FileInputStream(archive)).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                val raw = entry.name.replace('\\', '/')
                if (raw.startsWith("/") || raw.contains("..") || raw.startsWith("__MACOSX/")) {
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
        val wineDir = BionicRuntimeBootstrapper.wineDir(context, settings)
        val sevenZipBin = File(wineDir, "bin/7zz")
        if (!sevenZipBin.isFile || !sevenZipBin.canExecute()) {
            onLog("7zz binary unavailable; unpack .7z helper archive manually or extract runtime first")
            return false
        }
        val pb = ProcessBuilder(
            listOf(sevenZipBin.absolutePath, "x", "-y", "-snl", "-o${destDir.absolutePath}", archive.absolutePath),
        ).apply {
            directory(destDir)
            val libDir = File(wineDir, "lib").absolutePath
            val existingLd = environment()["LD_LIBRARY_PATH"].orEmpty()
            environment()["LD_LIBRARY_PATH"] = if (existingLd.isBlank()) libDir else "$libDir:$existingLd"
        }
        val rc = WineRuntimeUtils.executeProcess(pb, 60_000L, null, onLog)
        if (rc != 0) {
            onLog("7zz helper extraction exited with code $rc")
            return false
        }
        val hasSymlink = destDir.walkTopDown().any { runCatching { Files.isSymbolicLink(it.toPath()) }.getOrDefault(false) }
        if (hasSymlink) {
            onLog("Blocked symbolic link inside helper archive")
            return false
        }
        return true
    }

    private fun findHelperRootDir(extractRoot: File): File? =
        extractRoot.walkTopDown().maxDepth(3).firstOrNull { dir ->
            dir.isDirectory && dir.listFiles()?.any {
                it.isFile && WineRuntimeUtils.isHelperExeName(it.name)
            } == true
        }

    suspend fun importRootfsTarball(
        context: Context,
        fileUri: Uri,
        settings: AppSettings,
        onLog: (String) -> Unit,
    ): Boolean = withContext(Dispatchers.IO) {
        val displayName = queryDisplayName(context, fileUri) ?: "runtime-archive.tar.xz"
        val safeName = sanitizeFileName(displayName, "runtime-archive.tar.xz")
        val stageFile = File(context.cacheDir, safeName)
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
