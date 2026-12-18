package io.github.trespssr.vagwine.core

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Environment
import java.io.File
import java.util.Locale

data class StorageRoot(
    val label: String,
    val dir: File,
    val isRemovable: Boolean = false,
)

object LocalStoragePickerHelper {
    private val KNOWN_APP_EXE_NAMES = setOf(
        "vcds.exe",
        "vcds.exel",
        "vcds-32.exe",
        "vcdsloader.exe",
        "viiplusloader.exe",
    )

    private val SKIPPED_STORAGE_NAMES = setOf(
        "emulated",
        "self",
        "enc_emulated",
        "knox-emulated",
    )

    private val USB_MOUNT_PARENTS = listOf(
        "/mnt/usb_storage",
        "/mnt/media_rw",
        "/mnt/udisk",
        "/mnt/usb",
        "/mnt/external_sd",
    )

    @Suppress("DEPRECATION")
    fun discoverStorageRoots(context: Context): List<StorageRoot> {
        val roots = ArrayList<StorageRoot>()
        val seenCanonical = HashSet<String>()

        fun addIfReadable(label: String, candidate: File?, isRemovable: Boolean) {
            if (candidate == null || !candidate.exists() || !candidate.isDirectory || !candidate.canRead()) {
                return
            }
            val canonical = runCatching { candidate.canonicalPath }.getOrDefault(candidate.absolutePath)
            if (seenCanonical.add(canonical)) {
                roots += StorageRoot(label = label, dir = candidate, isRemovable = isRemovable)
            }
        }

        val downloadsDir = runCatching {
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        }.getOrNull()
        addIfReadable("Downloads", downloadsDir, isRemovable = false)

        val internalDir = runCatching {
            Environment.getExternalStorageDirectory()
        }.getOrNull()
        addIfReadable("Internal", internalDir, isRemovable = false)

        val internalCanonical = internalDir?.let { runCatching { it.canonicalPath }.getOrNull() }

        runCatching { context.getExternalFilesDirs(null) }.getOrNull()?.forEach { extDir ->
            val path = extDir?.absolutePath ?: return@forEach
            val idx = path.indexOf("/Android/data/")
            if (idx > 0) {
                val vol = File(path.substring(0, idx))
                val volCanonical = runCatching { vol.canonicalPath }.getOrDefault(vol.absolutePath)
                if (volCanonical != internalCanonical) {
                    addIfReadable("USB (${vol.name})", vol, isRemovable = true)
                }
            }
        }

        File("/storage").listFiles()?.sortedBy { it.name.lowercase(Locale.US) }?.forEach { entry ->
            if (!entry.isDirectory || entry.name.lowercase(Locale.US) in SKIPPED_STORAGE_NAMES) {
                return@forEach
            }
            addIfReadable("USB (${entry.name})", entry, isRemovable = true)
        }

        for (parentPath in USB_MOUNT_PARENTS) {
            val parent = File(parentPath)
            if (!parent.exists() || !parent.isDirectory || !parent.canRead()) continue
            val children = parent.listFiles()?.filter { it.isDirectory && it.canRead() }.orEmpty()
            if (children.isNotEmpty()) {
                children.sortedBy { it.name.lowercase(Locale.US) }.forEach { child ->
                    addIfReadable("USB (${child.name})", child, isRemovable = true)
                }
            } else {
                addIfReadable("USB (${parent.name})", parent, isRemovable = true)
            }
        }

        File("/mnt").listFiles()?.sortedBy { it.name.lowercase(Locale.US) }?.forEach { entry ->
            if (!entry.isDirectory || !entry.canRead()) return@forEach
            val lower = entry.name.lowercase(Locale.US)
            if (lower.startsWith("usb") || lower.startsWith("udisk") ||
                lower.startsWith("external_sd") || lower.startsWith("extsd")
            ) {
                val subDirs = entry.listFiles()?.filter { it.isDirectory && it.canRead() }.orEmpty()
                if (subDirs.isNotEmpty()) {
                    subDirs.sortedBy { it.name.lowercase(Locale.US) }.forEach { sub ->
                        addIfReadable("USB (${sub.name})", sub, isRemovable = true)
                    }
                } else {
                    addIfReadable("USB (${entry.name})", entry, isRemovable = true)
                }
            }
        }

        addIfReadable("App Folder", context.getExternalFilesDir(null), isRemovable = false)
        return roots
    }

    fun listEntries(
        dir: File,
        allowedExtensions: Set<String>? = null,
        showAllFiles: Boolean = false,
    ): List<File> {
        val raw = dir.listFiles() ?: return emptyList()
        val normalizedExts = allowedExtensions?.map { it.lowercase(Locale.US).trimStart('.') }?.toSet()
        val dirs = ArrayList<File>()
        val files = ArrayList<File>()
        for (entry in raw) {
            val name = entry.name
            if (!showAllFiles && name.startsWith(".")) continue
            if (entry.isDirectory) {
                dirs += entry
            } else if (entry.isFile) {
                if (showAllFiles || normalizedExts.isNullOrEmpty()) {
                    files += entry
                } else {
                    val ext = name.substringAfterLast('.', "").lowercase(Locale.US)
                    if (ext in normalizedExts) {
                        files += entry
                    }
                }
            }
        }
        val cmp = compareBy<File> { it.name.lowercase(Locale.US) }
        dirs.sortWith(cmp)
        files.sortWith(cmp)
        return dirs + files
    }

    fun folderContainsAppExe(dir: File): Boolean {
        val children = dir.listFiles() ?: return false
        return children.any { child ->
            child.isFile && child.name.lowercase(Locale.US) in KNOWN_APP_EXE_NAMES
        }
    }

    fun isSafActionAvailable(
        context: Context,
        action: String,
        mimeType: String? = null,
    ): Boolean {
        val intent = Intent(action).apply {
            if (action == Intent.ACTION_OPEN_DOCUMENT || action == Intent.ACTION_CREATE_DOCUMENT) {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = mimeType ?: "*/*"
            }
        }
        val resolved = runCatching {
            context.packageManager.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
        }.getOrNull().orEmpty()
        return resolved.any { info -> info.activityInfo?.exported == true }
    }

    fun formatFileSize(bytes: Long): String {
        if (bytes < 1024L) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024.0) return String.format(Locale.US, "%.1f KB", kb)
        val mb = kb / 1024.0
        if (mb < 1024.0) return String.format(Locale.US, "%.1f MB", mb)
        val gb = mb / 1024.0
        return String.format(Locale.US, "%.2f GB", gb)
    }
}
