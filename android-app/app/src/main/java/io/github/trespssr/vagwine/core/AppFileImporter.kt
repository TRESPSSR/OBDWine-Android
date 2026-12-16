package io.github.trespssr.vagwine.core

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.system.Os
import androidx.documentfile.provider.DocumentFile
import io.github.trespssr.vagwine.model.AppSettings
import java.io.File
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class AppFileImporter(
    private val rootShell: RootShell,
) {
    private fun shellQuote(v: String): String = rootShell.shellQuote(v)

    suspend fun importAppFolder(
        context: Context,
        treeUri: Uri,
        rootfs: String,
        winePrefix: String,
        useRoot: Boolean,
        onLog: (String) -> Unit,
    ): Boolean = withContext(Dispatchers.IO) {
        val rootDoc = DocumentFile.fromTreeUri(context, treeUri) ?: run {
            onLog("Unable to open selected folder URI")
            return@withContext false
        }

        if (!useRoot) {
            val destDir = File("${rootfs.trimEnd('/')}$winePrefix/drive_c/Ross-Tech/VCDS")
            destDir.mkdirs()
            return@withContext try {
                val fileCount = copyDocTreeNonRoot(context, rootDoc, destDir)
                if (fileCount == 0) {
                    onLog("Selected folder is empty")
                    false
                } else {
                    onLog("Imported $fileCount file(s) from ${rootDoc.name ?: "VCDS"} into ${destDir.absolutePath}")
                    true
                }
            } catch (t: Throwable) {
                onLog("Non-root import failed: ${t.message}")
                false
            }
        }

        val stageDir = File(context.cacheDir, "app-import")
        stageDir.deleteRecursively()
        stageDir.mkdirs()

        try {
            val fileCount = copyDocTreeNonRoot(context, rootDoc, stageDir)
            if (fileCount == 0) {
                onLog("Selected folder is empty")
                return@withContext false
            }
            onLog("Staged $fileCount file(s) from ${rootDoc.name ?: "folder"}")

            val destDir = "${rootfs.trimEnd('/')}$winePrefix/drive_c/Ross-Tech/VCDS"
            val script = """
                SRC=${shellQuote(stageDir.absolutePath)}
                DST=${shellQuote(destDir)}
                mkdir -p "${'$'}DST"
                cp -a "${'$'}SRC"/. "${'$'}DST"/
                chmod -R a+rX "${'$'}DST"
                for exe in "${'$'}DST"/*.exe "${'$'}DST"/*.EXE; do
                  [ -f "${'$'}exe" ] && chmod 755 "${'$'}exe"
                done
                chown -R 0:0 "${'$'}DST"
                printf '[vagwine] Imported %s into %s\n' ${shellQuote(rootDoc.name ?: "app")} "${'$'}DST"
            """.trimIndent()
            val res = rootShell.exec(script, timeoutSeconds = 120L)
            res.stdout.lineSequence().filter { it.isNotBlank() }.forEach(onLog)
            if (res.exitCode != 0) {
                res.stderr.lineSequence().filter { it.isNotBlank() }.forEach(onLog)
                return@withContext false
            }
            true
        } finally {
            stageDir.deleteRecursively()
        }
    }

    private fun copyDocTreeNonRoot(context: Context, doc: DocumentFile, dstDir: File): Int {
        dstDir.mkdirs()
        var count = 0
        for (child in doc.listFiles()) {
            val name = child.name ?: continue
            if (child.isDirectory) {
                count += copyDocTreeNonRoot(context, child, File(dstDir, name))
            } else if (child.isFile) {
                val outFile = File(dstDir, name)
                context.contentResolver.openInputStream(child.uri)?.use { input ->
                    outFile.outputStream().use { output -> input.copyTo(output) }
                }
                if (name.lowercase(Locale.US).endsWith(".exe")) {
                    runCatching { Os.chmod(outFile.absolutePath, 0b111_101_101) }
                }
                count++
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
        context.contentResolver.openInputStream(fileUri)?.use { input ->
            dstFile.outputStream().use { output -> input.copyTo(output) }
        } ?: run {
            onLog("Failed to read selected file: $displayName")
            return@withContext null
        }
        runCatching { Os.chmod(dstFile.absolutePath, 0b111_101_101) }
        onLog("Staged installer executable: ${dstFile.name} (${dstFile.length()} bytes)")
        dstFile
    }

    suspend fun importSingleFileToAppDir(
        context: Context,
        fileUri: Uri,
        settings: AppSettings,
        onLog: (String) -> Unit,
    ): File? = withContext(Dispatchers.IO) {
        val displayName = queryDisplayName(context, fileUri) ?: "Helper.exe"
        val safeName = displayName.replace(Regex("[^A-Za-z0-9._-]"), "_")
        if (!settings.useRootBackend) {
            return@withContext try {
                val rootfs = File(settings.effectiveRootfsPath(context))
                val targetDir = NonRootRuntimeBootstrapper.resolveVcdsDir(rootfs, settings).apply { mkdirs() }
                val dstFile = File(targetDir, safeName)
                context.contentResolver.openInputStream(fileUri)?.use { input ->
                    dstFile.outputStream().use { output -> input.copyTo(output) }
                } ?: run {
                    onLog("Failed to read selected file: $displayName")
                    return@withContext null
                }
                if (safeName.lowercase(Locale.US).endsWith(".exe")) {
                    runCatching { Os.chmod(dstFile.absolutePath, 0b111_101_101) }
                }
                onLog("Imported ${dstFile.name} (${dstFile.length()} bytes) into ${targetDir.absolutePath}")
                dstFile
            } catch (t: Throwable) {
                onLog("Import failed ($displayName): ${t.message}")
                null
            }
        }

        val stageDir = File(context.cacheDir, "app-single-import").apply {
            deleteRecursively()
            mkdirs()
        }
        val stagedFile = File(stageDir, safeName)
        return@withContext try {
            context.contentResolver.openInputStream(fileUri)?.use { input ->
                stagedFile.outputStream().use { output -> input.copyTo(output) }
            } ?: run {
                onLog("Failed to read selected file: $displayName")
                return@withContext null
            }
            stagedFile.setReadable(true, false)
            val rootfs = settings.normalizedRootfsPath.trimEnd('/')
            val winePrefix = settings.winePrefix
            val script = """
                ROOTFS=${shellQuote(rootfs)}
                WINE_PREFIX=${shellQuote(winePrefix)}
                SRC=${shellQuote(stagedFile.absolutePath)}
                FNAME=${shellQuote(safeName)}
                find_ci() {
                  local dir="${'$'}1" want="${'$'}(printf '%s' "${'$'}2" | tr '[:upper:]' '[:lower:]')" f
                  [ -d "${'$'}ROOTFS${'$'}dir" ] || return 1
                  for f in "${'$'}ROOTFS${'$'}dir"/*; do
                    [ -f "${'$'}f" ] || continue
                    if [ "${'$'}(printf '%s' "${'$'}{f##*/}" | tr '[:upper:]' '[:lower:]')" = "${'$'}want" ]; then
                      return 0
                    fi
                  done
                  return 1
                }
                vcds_dir="${'$'}WINE_PREFIX/drive_c/Ross-Tech/VCDS"
                ross="${'$'}WINE_PREFIX/drive_c/Ross-Tech"
                if ! find_ci "${'$'}vcds_dir" "VCDS.exe" && ! find_ci "${'$'}vcds_dir" "VCDS.exeL"; then
                  for d in "${'$'}ROOTFS${'$'}ross"/VCDS* "${'$'}ROOTFS${'$'}ross"/*; do
                    [ -d "${'$'}d" ] || continue
                    rel="${'$'}{d#"${'$'}ROOTFS"}"
                    if find_ci "${'$'}rel" "VCDS.exe" || find_ci "${'$'}rel" "VCDS.exeL"; then
                      vcds_dir="${'$'}rel"
                      break
                    fi
                  done
                fi
                DST_DIR="${'$'}ROOTFS${'$'}vcds_dir"
                mkdir -p "${'$'}DST_DIR"
                cp -f "${'$'}SRC" "${'$'}DST_DIR/${'$'}FNAME"
                case "${'$'}FNAME" in
                  *.exe|*.EXE) chmod 755 "${'$'}DST_DIR/${'$'}FNAME" ;;
                  *) chmod 644 "${'$'}DST_DIR/${'$'}FNAME" ;;
                esac
                chown 0:0 "${'$'}DST_DIR/${'$'}FNAME"
                printf '%s\n' "${'$'}DST_DIR/${'$'}FNAME"
            """.trimIndent()
            val res = rootShell.exec(script, timeoutSeconds = 30L)
            if (res.exitCode != 0) {
                res.stdout.lineSequence().filter { it.isNotBlank() }.forEach(onLog)
                res.stderr.lineSequence().filter { it.isNotBlank() }.forEach(onLog)
                return@withContext null
            }
            val destPath = res.stdout.lineSequence().lastOrNull { it.isNotBlank() }?.trim()
                ?: "$rootfs$winePrefix/drive_c/Ross-Tech/VCDS/$safeName"
            onLog("Imported $safeName (${stagedFile.length()} bytes) into $destPath")
            File(destPath)
        } catch (t: Throwable) {
            onLog("Root import failed ($displayName): ${t.message}")
            null
        } finally {
            stageDir.deleteRecursively()
        }
    }

    suspend fun importRootfsTarball(
        context: Context,
        fileUri: Uri,
        rootfs: String,
        useRoot: Boolean,
        onLog: (String) -> Unit,
    ): Boolean = withContext(Dispatchers.IO) {
        val displayName = queryDisplayName(context, fileUri) ?: "vcds-rootfs.tar.gz"
        val safeName = displayName.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val stageFile = File(context.cacheDir, safeName)
        stageFile.delete()
        try {
            onLog("Copying archive $displayName to cache...")
            context.contentResolver.openInputStream(fileUri)?.use { input ->
                stageFile.outputStream().use { output -> input.copyTo(output) }
            } ?: run {
                onLog("Unable to read selected tarball")
                return@withContext false
            }

            if (!useRoot) {
                return@withContext NonRootRuntimeBootstrapper.importArchiveIntoRootfs(
                    context = context,
                    archiveFile = stageFile,
                    rootfs = File(rootfs),
                    onLog = onLog,
                )
            }

            stageFile.setReadable(true, false)
            val script = ChrootScriptBuilder.buildImportTarballScript(rootfs, stageFile.absolutePath)
            val res = rootShell.exec(script, timeoutSeconds = 300L)
            res.stdout.lineSequence().filter { it.isNotBlank() }.forEach(onLog)
            if (res.exitCode != 0) {
                res.stderr.lineSequence().filter { it.isNotBlank() }.forEach(onLog)
                return@withContext false
            }
            true
        } finally {
            stageFile.delete()
        }
    }

    private fun queryDisplayName(context: Context, uri: Uri): String? {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) return c.getString(idx)
            }
        }
        return uri.lastPathSegment?.substringAfterLast('/')
    }
}
