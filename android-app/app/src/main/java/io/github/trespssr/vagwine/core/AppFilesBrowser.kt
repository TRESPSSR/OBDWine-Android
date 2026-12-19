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
        "exe", "exel", "dll", "sys", "so", "nls", "ttf", "otf", "xz", "gz", "tar", "reg",
        "rod", "clb", "lbl", "dat", "cfg", "idx",
    )

    private val PROTECTED_PATH_SEGMENTS = setOf(
        "bionic-wine", "wine-tmp", "vagwine-shims", "dosdevices", "windows", "dl-cache", "xkb",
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

    private fun isInsideRootPath(candidate: File, rootPath: String): Boolean {
        val targetPath = runCatching { candidate.canonicalPath }.getOrNull() ?: return false
        return targetPath == rootPath || targetPath.startsWith(rootPath + File.separator)
    }

    fun isInsideSandbox(candidate: File, sandboxRoot: File): Boolean {
        val rootPath = runCatching { sandboxRoot.canonicalPath }.getOrNull() ?: return false
        return isInsideRootPath(candidate, rootPath)
    }

    fun canNavigateUp(currentDir: File, sandboxRoot: File): Boolean = runCatching {
        val parent = currentDir.parentFile ?: return false
        currentDir.canonicalPath != sandboxRoot.canonicalPath && isInsideSandbox(parent, sandboxRoot)
    }.getOrDefault(false)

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

    private fun hasProtectedPathSegment(file: File, rootPath: String): Boolean {
        val canon = runCatching { file.canonicalPath }.getOrNull() ?: return true
        val rel = if (canon.startsWith(rootPath + File.separator)) {
            canon.substring(rootPath.length + 1)
        } else {
            canon
        }
        return rel.split('/').any { seg ->
            seg.lowercase(Locale.US) in PROTECTED_PATH_SEGMENTS || seg.lowercase(Locale.US) == "wine"
        }
    }

    private fun isProtectedFileName(name: String): Boolean {
        val lower = name.lowercase(Locale.US)
        if (!lower.contains('.')) return true
        if (lower.endsWith(".so") || lower.contains(".so.")) return true
        val ext = lower.substringAfterLast('.', "")
        return ext in PROTECTED_EXTENSIONS
    }

    fun isProtectedBinary(file: File, sandboxRoot: File): Boolean {
        if (!file.isFile) return true
        val rootPath = runCatching { sandboxRoot.canonicalPath }.getOrNull() ?: return true
        if (!isInsideRootPath(file, rootPath)) return true
        if (hasProtectedPathSegment(file, rootPath)) return true
        return isProtectedFileName(file.name)
    }

    fun listDirectory(dir: File, sandboxRoot: File): List<BrowserFileEntry> {
        val rootPath = runCatching { sandboxRoot.canonicalPath }.getOrNull() ?: return emptyList()
        if (!isInsideRootPath(dir, rootPath) || !dir.isDirectory) return emptyList()
        val entries = dir.listFiles() ?: return emptyList()
        return entries
            .filter { file -> isInsideRootPath(file, rootPath) }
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
                val isFile = file.isFile
                val canDelete = isFile &&
                    !hasProtectedPathSegment(file, rootPath) &&
                    !isProtectedFileName(file.name)
                BrowserFileEntry(
                    file = file,
                    name = file.name,
                    isDirectory = file.isDirectory,
                    sizeBytes = if (isFile) file.length() else 0L,
                    lastModifiedMs = file.lastModified(),
                    isViewableText = isFile && isViewableTextFile(file.name),
                    canDelete = canDelete,
                )
            }
    }

    fun readTextSmart(
        file: File,
        maxBytes: Int = 256 * 1024,
        sandboxRoot: File? = null,
    ): Pair<String, Boolean> {
        if (!file.isFile) return "" to false
        if (sandboxRoot != null && !isInsideSandbox(file, sandboxRoot)) return "" to false
        val totalLen = file.length()
        val toRead = totalLen.coerceAtMost(maxBytes.toLong()).toInt()
        val bytes = if (toRead > 0) {
            val buf = ByteArray(toRead)
            val got = runCatching {
                RandomAccessFile(file, "r").use { raf ->
                    var readTotal = 0
                    while (readTotal < toRead) {
                        val n = raf.read(buf, readTotal, toRead - readTotal)
                        if (n <= 0) break
                        readTotal += n
                    }
                    readTotal
                }
            }.getOrDefault(0)
            if (got == toRead) buf else buf.copyOf(got)
        } else {
            ByteArray(0)
        }
        val truncated = totalLen > maxBytes.toLong()
        val text = decodeUtf8OrCp1251(bytes, trimIncompleteUtf8 = truncated)
        return text to truncated
    }

    internal fun trimIncompleteUtf8Tail(bytes: ByteArray): ByteArray {
        if (bytes.isEmpty()) return bytes
        val n = bytes.size
        val minIdx = (n - 4).coerceAtLeast(0)
        var i = n - 1
        while (i >= minIdx) {
            val b = bytes[i].toInt() and 0xFF
            if ((b and 0x80) == 0x00) {
                return bytes
            }
            if ((b and 0xC0) == 0xC0) {
                val expected = when {
                    (b and 0xE0) == 0xC0 -> 2
                    (b and 0xF0) == 0xE0 -> 3
                    (b and 0xF8) == 0xF0 -> 4
                    else -> return bytes
                }
                val available = n - i
                return if (available < expected) bytes.copyOf(i) else bytes
            }
            i--
        }
        return bytes
    }

    internal fun decodeUtf8OrCp1251(bytes: ByteArray, trimIncompleteUtf8: Boolean = false): String {
        val utf8Candidate = if (trimIncompleteUtf8) trimIncompleteUtf8Tail(bytes) else bytes
        val utf8Decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return try {
            utf8Decoder.decode(ByteBuffer.wrap(utf8Candidate)).toString()
        } catch (_: Throwable) {
            val charsetName = if (looksLikeCp1251(bytes)) "windows-1251" else "windows-1252"
            Charset.forName(charsetName).decode(ByteBuffer.wrap(bytes)).toString()
        }
    }

    private fun looksLikeCp1251(bytes: ByteArray): Boolean {
        var cyrillicPairs = 0
        var isolatedHigh = 0
        var i = 0
        while (i < bytes.size) {
            val b = bytes[i].toInt() and 0xFF
            if (b in 0xC0..0xFF) {
                var runLen = 1
                var j = i + 1
                while (j < bytes.size && (bytes[j].toInt() and 0xFF) in 0xC0..0xFF) {
                    runLen++
                    j++
                }
                if (runLen >= 2) {
                    cyrillicPairs += runLen - 1
                } else {
                    isolatedHigh++
                }
                i = j
            } else {
                if (b in 0x80..0xBF) {
                    isolatedHigh++
                }
                i++
            }
        }
        return cyrillicPairs >= 2 && cyrillicPairs >= isolatedHigh
    }

    fun formatFileSize(bytes: Long): String = WineRuntimeUtils.formatFileSize(bytes)
}
