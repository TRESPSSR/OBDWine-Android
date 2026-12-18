package io.github.trespssr.vagwine.core

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.system.Os
import androidx.documentfile.provider.DocumentFile
import io.github.trespssr.vagwine.model.AppSettings
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.util.Locale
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
        val destDir = File(engine.winePrefixDir(context, settings), "drive_c/Ross-Tech/VCDS")
        destDir.mkdirs()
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
        val destDir = File(engine.winePrefixDir(context, settings), "drive_c/Ross-Tech/VCDS")
        destDir.mkdirs()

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

    private fun copyLocalTree(srcDir: File, dstDir: File): Int {
        dstDir.mkdirs()
        var count = 0
        val children = srcDir.listFiles() ?: return 0
        for (child in children) {
            val rawName = child.name
            if (rawName == "." || rawName == ".." || rawName.contains('/') || rawName.contains('\\')) {
                continue
            }
            if (runCatching { Files.isSymbolicLink(child.toPath()) }.getOrDefault(false)) {
                continue
            }
            if (child.isDirectory) {
                count += copyLocalTree(child, File(dstDir, rawName))
            } else if (child.isFile) {
                val outFile = File(dstDir, rawName)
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

    private fun copyDocTreeNonRoot(context: Context, doc: DocumentFile, dstDir: File): Int {
        dstDir.mkdirs()
        var count = 0
        for (child in doc.listFiles()) {
            val rawName = child.name ?: continue
            if (rawName == "." || rawName == ".." || rawName.contains('/') || rawName.contains('\\')) {
                continue
            }
            if (child.isDirectory) {
                count += copyDocTreeNonRoot(context, child, File(dstDir, rawName))
            } else if (child.isFile) {
                val outFile = File(dstDir, rawName)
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

    suspend fun stageInstallerExe(
        context: Context,
        fileUri: Uri,
        onLog: (String) -> Unit,
    ): File? = withContext(Dispatchers.IO) {
        val displayName = queryDisplayName(context, fileUri) ?: "VCDS-Installer.exe"
        val safeName = displayName.replace(Regex("[^A-Za-z0-9._-]"), "_")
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
        val safeName = displayName.replace(Regex("[^A-Za-z0-9._-]"), "_")
        var tmpFile: File? = null
        try {
            val engine = RuntimeEngineRegistry.forSettings(settings)
            val targetDir = engine.appDir(context, settings).apply { mkdirs() }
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
            if (safeName.lowercase(Locale.US).endsWith(".exe")) {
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

    suspend fun importRootfsTarball(
        context: Context,
        fileUri: Uri,
        settings: AppSettings,
        onLog: (String) -> Unit,
    ): Boolean = withContext(Dispatchers.IO) {
        val displayName = queryDisplayName(context, fileUri) ?: "runtime-archive.tar.xz"
        val safeName = displayName.replace(Regex("[^A-Za-z0-9._-]"), "_")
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
