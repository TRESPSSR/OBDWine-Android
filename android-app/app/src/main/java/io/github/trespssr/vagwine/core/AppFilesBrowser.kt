package io.github.trespssr.vagwine.core

import android.content.Context
import io.github.trespssr.vagwine.model.AppSettings
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.Locale

enum class QuickFolder(val id: String) {
    VCDS_LOGS("logs"),
    VCDS_DEBUG("debug"),
    VCDS_SCANS("scans"),
    VCDS_ROOT("app"),
    DRIVE_C("drive_c"),
    SESSION_LOGS("session_logs"),
}

data class BrowserFileEntry(
    val file: File,
    val name: String,
    val isDirectory: Boolean,
    val sizeBytes: Long,
    val lastModifiedMs: Long,
    val isViewableText: Boolean,
    val canDelete: Boolean,
)

object AppFilesBrowser {
    private val TEXT_EXTENSIONS = setOf(
        "txt", "log", "csv", "cfg", "ini", "xml", "json", "lbl", "htm", "html", "asc", "md", "reg",
    )

    private val PROTECTED_EXTENSIONS = setOf(
        "exe", "exel", "dll", "sys", "so", "nls", "ttf", "otf", "xz", "gz", "tar",
    )

    fun resolveSandboxRoot(context: Context): File = context.filesDir.canonicalFile

    fun resolveQuickFolder(context: Context, settings: AppSettings, folder: QuickFolder): File {
        val engine = RuntimeEngineRegistry.forSettings(settings)
        val appDir = engine.appDir(context, settings)
        val prefixDir = engine.winePrefixDir(context, settings)
        return when (folder) {
            QuickFolder.VCDS_LOGS -> findSubdirIgnoreCase(appDir, "Logs")
            QuickFolder.VCDS_DEBUG -> findSubdirIgnoreCase(appDir, "Debug")
            QuickFolder.VCDS_SCANS -> findSubdirIgnoreCase(appDir, "Scans")
            QuickFolder.VCDS_ROOT -> appDir
            QuickFolder.DRIVE_C -> File(prefixDir, "drive_c")
            QuickFolder.SESSION_LOGS -> File(context.filesDir, "logs")
        }
    }

    private fun findSubdirIgnoreCase(parent: File, childName: String): File {
        val match = parent.listFiles()?.firstOrNull {
            it.isDirectory && it.name.equals(childName, ignoreCase = true)
        }
        return match ?: File(parent, childName)
    }

    fun isInsideSandbox(candidate: File, sandboxRoot: File): Boolean {
        val rootPath = runCatching { sandboxRoot.canonicalPath }.getOrNull() ?: return false
        val targetPath = runCatching { candidate.canonicalPath }.getOrNull() ?: return false
        return targetPath == rootPath || targetPath.startsWith(rootPath + File.separator)
    }

    fun canNavigateUp(currentDir: File, sandboxRoot: File): Boolean {
        val parent = currentDir.parentFile ?: return false
        return currentDir.canonicalPath != sandboxRoot.canonicalPath && isInsideSandbox(parent, sandboxRoot)
    }

    fun relativePathLabel(dir: File, sandboxRoot: File): String {
        val rootPath = runCatching { sandboxRoot.canonicalPath }.getOrNull() ?: return dir.absolutePath
        val targetPath = runCatching { dir.canonicalPath }.getOrNull() ?: return dir.absolutePath
        if (targetPath == rootPath) return "/"
        return if (targetPath.startsWith(rootPath + File.separator)) {
            "/" + targetPath.substring(rootPath.length + 1)
        } else {
            dir.absolutePath
        }
    }

    fun isViewableTextFile(name: String): Boolean {
        val ext = name.substringAfterLast('.', "").lowercase(Locale.US)
        return ext in TEXT_EXTENSIONS
    }

    fun isProtectedBinary(file: File, sandboxRoot: File): Boolean {
        if (!file.isFile) return true
        if (!isInsideSandbox(file, sandboxRoot)) return true
        val ext = file.name.substringAfterLast('.', "").lowercase(Locale.US)
        return ext in PROTECTED_EXTENSIONS
    }

    fun listDirectory(dir: File, sandboxRoot: File): List<BrowserFileEntry> {
        if (!isInsideSandbox(dir, sandboxRoot) || !dir.isDirectory) return emptyList()
        val entries = dir.listFiles() ?: return emptyList()
        return entries
            .sortedWith(
                compareBy<File> { !it.isDirectory }
                    .thenComparator { a, b ->
                        if (a.isDirectory && b.isDirectory) {
                            a.name.compareTo(b.name, ignoreCase = true)
                        } else {
                            b.lastModified().compareTo(a.lastModified())
                        }
                    },
            )
            .map { file ->
                BrowserFileEntry(
                    file = file,
                    name = file.name,
                    isDirectory = file.isDirectory,
                    sizeBytes = if (file.isFile) file.length() else 0L,
                    lastModifiedMs = file.lastModified(),
                    isViewableText = file.isFile && isViewableTextFile(file.name),
                    canDelete = !isProtectedBinary(file, sandboxRoot),
                )
            }
    }

    fun readTextSmart(file: File, maxBytes: Int = 256 * 1024): Pair<String, Boolean> {
        if (!file.isFile) return "" to false
        val totalLen = file.length()
        val toRead = totalLen.coerceAtMost(maxBytes.toLong()).toInt()
        val bytes = ByteArray(toRead)
        if (toRead > 0) {
            RandomAccessFile(file, "r").use { raf ->
                raf.readFully(bytes)
            }
        }
        val text = decodeUtf8OrCp1251(bytes)
        return text to (totalLen > maxBytes.toLong())
    }

    internal fun decodeUtf8OrCp1251(bytes: ByteArray): String {
        val utf8Decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return try {
            utf8Decoder.decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: Throwable) {
            Charset.forName("windows-1251").decode(ByteBuffer.wrap(bytes)).toString()
        }
    }

    fun formatFileSize(bytes: Long): String = when {
        bytes < 1024L -> "$bytes B"
        bytes < 1024L * 1024L -> "%.1f KB".format(Locale.US, bytes / 1024.0)
        else -> "%.1f MB".format(Locale.US, bytes / (1024.0 * 1024.0))
    }
}
