package io.github.trespssr.vagwine.core

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.system.Os
import io.github.trespssr.vagwine.BuildConfig
import java.io.BufferedInputStream
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.nio.file.Paths
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import org.apache.commons.compress.compressors.xz.XZCompressorInputStream
import org.apache.commons.compress.compressors.zstandard.ZstdCompressorInputStream

object WineRuntimeUtils {
    private val WINE_PROCESS_MARKERS = listOf(
        "wineserver",
        "wine-preloader",
        "VCDS.exe",
        "VCDSLoader.exe",
        "VIIPlusLoader.exe",
    )

    fun findCaseInsensitive(dir: File, targetName: String): File? {
        if (!dir.isDirectory) return null
        val exact = File(dir, targetName)
        if (exact.exists()) return exact
        return dir.listFiles()?.firstOrNull { it.name.equals(targetName, ignoreCase = true) }
    }

    private val SUB_UTILITY_NAMES = setOf(
        "vcds-64.exe",
        "vcds-arm.exe",
        "vcscope.exe",
        "lcode.exe",
        "tdigraph.exe",
        "rt-updater.exe",
        "vcds-config.exe",
        "vcdsconfig.exe",
    )

    private val REDIST_TOKENS = listOf(
        "installer", "setup", "uninst", "unins0", "dpinst", "vcredist", "vc_redist", "dxsetup", "ndp", "dotnet", "crash", "update",
    )

    private val SKIP_DRIVE_C_DIRS = setOf(
        "windows", "users", "dosdevices", "programdata",
    )

    private val ftdiBackupLock = Any()
    private val ftdiStageOwners = HashMap<String, String>()

    private val SKIP_PROGRAM_FILES_DIRS = setOf(
        "common files", "internet explorer",
    )

    fun isExcludedFromAppDiscovery(fileName: String): Boolean {
        val lower = fileName.lowercase(Locale.US)
        if (!lower.endsWith(".exe") && !lower.endsWith(".exel")) return true
        if (isHelperExeName(fileName)) return true
        if (lower in SUB_UTILITY_NAMES) return true
        if (lower.endsWith("-64.exe") && lower.startsWith("vcds-")) return true
        if (lower.endsWith("-arm.exe") && lower.startsWith("vcds-")) return true
        if (REDIST_TOKENS.any { lower.contains(it) }) return true
        return false
    }

    fun primaryExeRank(file: File, prefixDriveC: File? = null): Int {
        val lower = file.name.lowercase(Locale.US)
        return when {
            lower == "vcds.exe" || lower == "vcds.exel" -> 100
            (lower.startsWith("vcds-") && lower.endsWith(".exe")) || lower == "vcdslite.exe" -> 95
            lower.startsWith("вася") ||
                lower == "vd.exe" ||
                lower.startsWith("vasya") ||
                lower.startsWith("vagcom") ||
                lower.startsWith("vag-com") ||
                lower.startsWith("forscan") ||
                lower.startsWith("carport") ||
                lower == "mainmenu.exe" ||
                lower == "inpaload.exe" ||
                lower == "inpa.exe" ||
                lower == "ncsexper.exe" ||
                lower == "tool32.exe" ||
                lower == "op-com.exe" ||
                lower == "opcom.exe" ||
                lower == "multiecuscan.exe" ||
                lower == "freessm.exe" ||
                lower == "bmwscan140.exe" ||
                lower == "bmwscanner.exe" ||
                lower == "ndsii.exe" ||
                lower == "ndsiii.exe" ||
                lower == "hds.exe" ||
                lower == "ecuflash.exe" -> 90
            else -> {
                if (prefixDriveC != null) {
                    val parentName = file.parentFile?.name?.lowercase(Locale.US).orEmpty()
                    val grandParentName = file.parentFile?.parentFile?.name?.lowercase(Locale.US).orEmpty()
                    if (parentName.contains("ross-tech") || grandParentName.contains("ross-tech")) 80 else 50
                } else {
                    50
                }
            }
        }
    }

    fun findPrimaryExeInDir(dir: File): File? {
        if (!dir.isDirectory) return null
        val candidates = dir.listFiles()?.filter { file ->
            file.isFile &&
                !isExcludedFromAppDiscovery(file.name) &&
                PeHeaderParser.parseEntryPage(file) != null
        }.orEmpty()
        return candidates.maxWithOrNull(
            compareBy<File> { primaryExeRank(it) }
                .thenBy { it.lastModified() },
        )
    }

    fun discoverInstalledApps(prefixDir: File): List<File> {
        val driveC = File(prefixDir, "drive_c")
        if (!driveC.isDirectory) return emptyList()
        val found = mutableListOf<File>()

        fun walk(dir: File, depth: Int, inProgramFiles: Boolean) {
            if (depth > 4) return
            val children = dir.listFiles() ?: return
            for (child in children) {
                if (runCatching { Files.isSymbolicLink(child.toPath()) }.getOrDefault(false)) continue
                val lower = child.name.lowercase(Locale.US)
                if (child.isDirectory) {
                    if (lower.startsWith(".vagwine-")) continue
                    if (depth == 0 && lower in SKIP_DRIVE_C_DIRS) continue
                    if (inProgramFiles && (lower in SKIP_PROGRAM_FILES_DIRS || lower.startsWith("windows"))) continue
                    val nextInPf = inProgramFiles || (depth == 0 && (lower == "program files" || lower == "program files (x86)"))
                    walk(child, depth + 1, nextInPf)
                } else if (child.isFile && !isExcludedFromAppDiscovery(child.name)) {
                    if (PeHeaderParser.parseEntryPage(child) != null) {
                        found += child
                    }
                }
            }
        }

        walk(driveC, depth = 0, inProgramFiles = false)
        return found.sortedWith(
            compareByDescending<File> { primaryExeRank(it, driveC) }
                .thenByDescending { it.lastModified() },
        )
    }

    fun hasVcdsExe(dir: File): Boolean =
        findPrimaryExeInDir(dir) != null ||
            findCaseInsensitive(dir, "VCDS.exe")?.isFile == true ||
            findCaseInsensitive(dir, "VCDS.exeL")?.isFile == true

    fun isHelperExeName(fileName: String): Boolean {
        val lower = fileName.lowercase(Locale.US)
        if (!lower.endsWith(".exe")) return false
        if (lower == "vcds.exe" || lower == "vcds.exel" || lower == "vcds-32.exe") return false
        if (lower.contains("installer") ||
            lower.contains("setup") ||
            lower.contains("uninst") ||
            lower.contains("-full") ||
            lower.contains("_full")
        ) {
            return false
        }
        return lower.startsWith("vcdsloader") ||
            lower.startsWith("viiplusloader") ||
            lower.startsWith("vcds-loader") ||
            lower.startsWith("rt-loader")
    }

    fun findSerialHelperExe(appDir: File): File? {
        if (!appDir.isDirectory) return null
        findCaseInsensitive(appDir, "VCDSLoader.exe")?.takeIf { it.isFile }?.let { return it }
        val exeFiles = appDir.listFiles()?.filter { it.isFile && isHelperExeName(it.name) }.orEmpty()
        return exeFiles
            .filter { it.name.lowercase(Locale.US).startsWith("vcdsloader") }
            .maxByOrNull { it.lastModified() }
            ?: exeFiles
                .filter { !it.name.lowercase(Locale.US).startsWith("viiplusloader") }
                .maxByOrNull { it.lastModified() }
    }

    fun findHidHelperExe(prefixDir: File, appDir: File): File? {
        val searchDirs = listOf(
            File(prefixDir, "drive_c/Program Files (x86)/VIIPlusLoader"),
            File(prefixDir, "drive_c/Program Files/VIIPlusLoader"),
            File(prefixDir, "drive_c/VIIPlusLoader"),
            appDir,
        )
        for (dir in searchDirs) {
            findCaseInsensitive(dir, "VIIPlusLoader.exe")?.takeIf { it.isFile }?.let { return it }
        }
        val variants = searchDirs.flatMap { dir ->
            if (!dir.isDirectory) emptyList()
            else dir.listFiles()?.filter {
                it.isFile &&
                    isHelperExeName(it.name) &&
                    it.name.lowercase(Locale.US).startsWith("viiplusloader")
            }.orEmpty()
        }
        return variants.maxByOrNull { it.lastModified() }
    }

    fun clearFtdiBackupMarkers(targetDir: File) {
        synchronized(ftdiBackupLock) {
            if (!targetDir.isDirectory) return
            val canon = runCatching { targetDir.canonicalPath }.getOrNull()
            if (canon != null) ftdiStageOwners.remove(canon)
            targetDir.listFiles()?.forEach { file ->
                if (file.isFile && (
                        file.name.endsWith(".vagwine-orig", ignoreCase = true) ||
                            file.name.endsWith(".vagwine-staged", ignoreCase = true)
                        )
                ) {
                    runCatching { file.delete() }
                }
            }
        }
    }

    fun stageFtdiDllOverride(
        targetDir: File,
        shimDll: File,
        dllName: String,
        backups: MutableList<Pair<File, File>>,
        onLog: (String) -> Unit,
        ownerToken: String? = null,
        sync: Boolean = true,
    ) = synchronized(ftdiBackupLock) {
        if (!shimDll.isFile) {
            onLog("[usb] Missing FTDI shim asset at ${shimDll.absolutePath}")
            return
        }
        val canon = runCatching { targetDir.canonicalPath }.getOrNull()
        if (canon != null && ownerToken != null) {
            ftdiStageOwners[canon] = ownerToken
        }
        val existing = findCaseInsensitive(targetDir, dllName)
        val targetFile = existing ?: File(targetDir, dllName)
        val backupFile = File(targetDir, "${targetFile.name}.vagwine-orig")
        val markerFile = File(targetDir, "${targetFile.name}.vagwine-staged")
        if (targetFile.isFile && !backupFile.exists() && !markerFile.exists()) {
            val tmpBak = File(targetDir, ".${targetFile.name}.${System.nanoTime()}.bak.tmp")
            try {
                targetFile.copyTo(tmpBak, overwrite = true)
                setFileMode(tmpBak, executable = true)
                if (!tmpBak.renameTo(backupFile)) {
                    if (!backupFile.exists()) {
                        tmpBak.copyTo(backupFile, overwrite = false)
                        setFileMode(backupFile, executable = true)
                    }
                    tmpBak.delete()
                }
            } finally {
                if (tmpBak.exists()) tmpBak.delete()
            }
        }
        runCatching { markerFile.writeText("1", Charsets.UTF_8) }
        writeBytesAtomicallyIfChanged(targetFile, shimDll.readBytes(), executable = true, sync = sync)
        backups += targetFile to backupFile
        onLog("[usb] Active FTDI D2XX shim -> ${targetFile.name}")
    }

    fun restoreOrphanedFtdiBackups(
        targetDir: File,
        onLog: (String) -> Unit,
        isCleanTeardown: Boolean = false,
        ownerToken: String? = null,
    ) = synchronized(ftdiBackupLock) {
        if (!targetDir.isDirectory) return
        val canon = runCatching { targetDir.canonicalPath }.getOrNull()
        if (canon != null) {
            val activeOwner = ftdiStageOwners[canon]
            if (activeOwner != null && activeOwner != ownerToken) {
                return
            }
            if (activeOwner != null && activeOwner == ownerToken) {
                ftdiStageOwners.remove(canon)
            }
        }
        val backups = targetDir.listFiles()?.filter {
            it.isFile && it.name.endsWith(".vagwine-orig", ignoreCase = true)
        }.orEmpty()
        for (backup in backups) {
            val origName = backup.name.dropLast(".vagwine-orig".length)
            if (origName.isBlank()) continue
            val target = findCaseInsensitive(targetDir, origName) ?: File(targetDir, origName)
            val marker = File(targetDir, "${origName}.vagwine-staged")
            val restored = runCatching {
                val tmp = File(targetDir, ".${origName}.${System.nanoTime()}.restore.tmp")
                try {
                    backup.copyTo(tmp, overwrite = true)
                    setFileMode(tmp, executable = true)
                    if (!tmp.renameTo(target)) {
                        tmp.copyTo(target, overwrite = true)
                        setFileMode(target, executable = true)
                        tmp.delete()
                    }
                    true
                } finally {
                    if (tmp.exists()) tmp.delete()
                }
            }.getOrDefault(false)
            if (restored) {
                backup.delete()
                marker.delete()
                if (isCleanTeardown) {
                    onLog("[usb] Restored original $origName")
                } else {
                    onLog("[usb] Restored original $origName after interrupted session")
                }
            }
        }

        val orphanMarkers = targetDir.listFiles()?.filter {
            it.isFile && it.name.endsWith(".vagwine-staged", ignoreCase = true)
        }.orEmpty()
        for (marker in orphanMarkers) {
            val origName = marker.name.dropLast(".vagwine-staged".length)
            if (origName.isBlank()) continue
            val backup = File(targetDir, "${origName}.vagwine-orig")
            if (!backup.exists()) {
                val stagedTarget = findCaseInsensitive(targetDir, origName)
                stagedTarget?.delete()
                marker.delete()
                onLog("[usb] Removed orphaned staged shim $origName")
            }
        }
    }

    private fun setFileMode(file: File, executable: Boolean) {
        val posixMode = if (executable) 0b111_101_101 else 0b110_100_100
        runCatching {
            Os.chmod(file.absolutePath, posixMode)
        }.onFailure {
            file.setReadable(true, false)
            file.setWritable(true, true)
            file.setExecutable(executable, false)
        }
    }

    private fun createSymlink(linkFile: File, targetPath: String) {
        runCatching {
            Files.createSymbolicLink(linkFile.toPath(), Paths.get(targetPath))
        }.onFailure {
            runCatching { Os.symlink(targetPath, linkFile.absolutePath) }
        }
    }

    fun executeProcess(
        pb: ProcessBuilder,
        timeoutMs: Long,
        onProcessStarted: ((Process) -> Unit)? = null,
        onLog: (String) -> Unit,
    ): Int = executeProcess(
        pb = pb,
        timeoutMs = timeoutMs,
        onProcessStarted = onProcessStarted,
        startProcess = { it.start() },
        onLog = onLog,
    )

    fun executeProcess(
        pb: ProcessBuilder,
        timeoutMs: Long,
        onProcessStarted: ((Process) -> Unit)?,
        startProcess: (ProcessBuilder) -> Process,
        onLog: (String) -> Unit,
    ): Int {
        pb.redirectErrorStream(true)
        val proc = startProcess(pb)
        onProcessStarted?.invoke(proc)

        val readerThread = Thread({
            try {
                BufferedReader(InputStreamReader(proc.inputStream)).use { reader ->
                    var line: String?
                    while (reader.readLine().also { line = it } != null) {
                        val trimmed = line?.trimEnd() ?: continue
                        if (trimmed.isNotEmpty()) {
                            onLog(trimmed)
                        }
                    }
                }
            } catch (_: Throwable) {
                // Stream closed cleanly when process exits or is destroyed.
            }
        }, "vagwine-proc-reader").apply {
            isDaemon = true
            start()
        }

        val exitCode = try {
            if (timeoutMs > 0L) {
                val finished = proc.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
                if (!finished) {
                    proc.destroyForcibly()
                    proc.waitFor(2_000L, TimeUnit.MILLISECONDS)
                    124
                } else {
                    proc.exitValue()
                }
            } else {
                proc.waitFor()
            }
        } catch (ie: InterruptedException) {
            proc.destroyForcibly()
            runCatching { proc.waitFor(2_000L, TimeUnit.MILLISECONDS) }
            Thread.currentThread().interrupt()
            throw ie
        }

        runCatching { readerThread.join(1_500L) }
        return exitCode
    }

    fun buildApkAssetStamp(
        versionCode: Int,
        versionName: String,
        apkLastUpdateTime: Long,
        apkFileLength: Long,
    ): String = "$versionCode:$versionName:$apkLastUpdateTime:$apkFileLength"

    fun currentApkAssetStamp(context: Context): String? {
        val pkgInfo = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(
                    context.packageName,
                    PackageManager.PackageInfoFlags.of(0L),
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(context.packageName, 0)
            }
        }.getOrNull()
        val lastUpdate = pkgInfo?.lastUpdateTime ?: 0L
        val apkLen = runCatching {
            val dir = context.applicationInfo?.sourceDir
            if (dir.isNullOrBlank()) 0L else File(dir).length()
        }.getOrDefault(0L)
        if (lastUpdate <= 0L && apkLen <= 0L) return null
        return buildApkAssetStamp(
            versionCode = BuildConfig.VERSION_CODE,
            versionName = BuildConfig.VERSION_NAME,
            apkLastUpdateTime = lastUpdate,
            apkFileLength = apkLen,
        )
    }

    fun extractShimsToDir(context: Context, shimsBase: File) {
        for (legacyAbi in listOf("x86_64", "aarch64", "locales")) {
            val staleDir = File(shimsBase, legacyAbi)
            if (staleDir.exists()) {
                staleDir.deleteRecursively()
            }
        }
        for (abi in listOf("win32", "win64")) {
            val names = runCatching { context.assets.list("shims/$abi").orEmpty().toList() }
                .getOrDefault(emptyList())
            if (names.isEmpty()) continue
            val dstDir = File(shimsBase, abi).apply { mkdirs() }
            for (name in names) {
                val out = File(dstDir, name)
                val bytes = context.assets.open("shims/$abi/$name").use { it.readBytes() }
                writeBytesAtomicallyIfChanged(out, bytes, executable = true)
            }
        }
    }

    fun writeBytesAtomicallyIfChanged(
        target: File,
        bytes: ByteArray,
        executable: Boolean,
        sync: Boolean = true,
    ): Boolean {
        val parent = target.parentFile ?: error("Missing parent for ${target.absolutePath}")
        parent.mkdirs()

        val desiredMode = if (executable) 0b111_101_101 else 0b110_100_100
        if (target.isFile && target.length() == bytes.size.toLong()) {
            val existing = runCatching { target.readBytes() }.getOrNull()
            if (existing != null && existing.contentEquals(bytes)) {
                val currentMode = runCatching { Os.stat(target.absolutePath).st_mode and 0b111_111_111 }.getOrNull()
                if (currentMode != null && currentMode != desiredMode) {
                    setFileMode(target, executable)
                }
                return false
            }
        }

        val temp = File(parent, ".${target.name}.${System.nanoTime()}.tmp")
        try {
            FileOutputStream(temp).use { fos ->
                fos.write(bytes)
                if (sync) {
                    fos.fd.sync()
                }
            }
            setFileMode(temp, executable)
            if (!temp.renameTo(target)) {
                temp.copyTo(target, overwrite = true)
                setFileMode(target, executable)
                temp.delete()
            }
            return true
        } finally {
            if (temp.exists()) {
                temp.delete()
            }
        }
    }

    fun isWinePrefixReady(prefixHost: File): Boolean {
        val systemReg = File(prefixHost, "system.reg")
        val kernel32 = File(prefixHost, "drive_c/windows/system32/kernel32.dll")
        val wow64Kernel32 = File(prefixHost, "drive_c/windows/syswow64/kernel32.dll")
        return systemReg.isFile &&
            systemReg.length() >= 4096L &&
            kernel32.isFile &&
            wow64Kernel32.isFile
    }

    private fun replaceSymlink(linkFile: File, targetPath: String) {
        val path = linkFile.toPath()
        if (Files.isSymbolicLink(path)) {
            runCatching { Files.deleteIfExists(path) }
        } else if (linkFile.exists()) {
            linkFile.deleteRecursively()
        }
        createSymlink(linkFile, targetPath)
    }

    fun ensureDosDevicesLinks(prefixHost: File) {
        File(prefixHost, "drive_c").mkdirs()
        val dosdevices = File(prefixHost, "dosdevices").apply { mkdirs() }
        val driveC = File(dosdevices, "c:")
        val cTarget = runCatching { Files.readSymbolicLink(driveC.toPath()).toString() }.getOrNull()
        if (!Files.isSymbolicLink(driveC.toPath()) || cTarget != "../drive_c") {
            replaceSymlink(driveC, "../drive_c")
        }
        val driveZ = File(dosdevices, "z:")
        val zTarget = runCatching { Files.readSymbolicLink(driveZ.toPath()).toString() }.getOrNull()
        if (!Files.isSymbolicLink(driveZ.toPath()) || zTarget != "/") {
            replaceSymlink(driveZ, "/")
        }
    }

    fun extractTarArchive(
        archiveFile: File,
        destDir: File,
        stripComponents: Int = 0,
        onProgress: ((String) -> Unit)? = null,
    ) {
        FileInputStream(archiveFile).use { fis ->
            extractTarInputStream(fis, archiveFile.name, destDir, stripComponents, onProgress)
        }
    }

    fun extractTarInputStream(
        rawInput: InputStream,
        archiveNameHint: String,
        destDir: File,
        stripComponents: Int = 0,
        onProgress: ((String) -> Unit)? = null,
    ) {
        destDir.mkdirs()
        BufferedInputStream(rawInput, 64 * 1024).use { rawBis ->
            val header = ByteArray(6)
            rawBis.mark(header.size)
            var got = 0
            while (got < header.size) {
                val n = rawBis.read(header, got, header.size - got)
                if (n <= 0) break
                got += n
            }
            rawBis.reset()

            val isGzipMagic = got >= 2 &&
                (header[0].toInt() and 0xFF) == 0x1F &&
                (header[1].toInt() and 0xFF) == 0x8B
            val isXzMagic = got >= 6 &&
                (header[0].toInt() and 0xFF) == 0xFD &&
                header[1] == '7'.code.toByte() &&
                header[2] == 'z'.code.toByte() &&
                header[3] == 'X'.code.toByte() &&
                header[4] == 'Z'.code.toByte() &&
                header[5] == 0.toByte()
            val isZstdMagic = got >= 4 &&
                (header[0].toInt() and 0xFF) == 0x28 &&
                (header[1].toInt() and 0xFF) == 0xB5 &&
                (header[2].toInt() and 0xFF) == 0x2F &&
                (header[3].toInt() and 0xFF) == 0xFD

            val decompressed: InputStream = when {
                isXzMagic -> XZCompressorInputStream(rawBis)
                isZstdMagic -> ZstdCompressorInputStream(rawBis)
                isGzipMagic -> GzipCompressorInputStream(rawBis)
                archiveNameHint.endsWith(".tar.xz", ignoreCase = true) ||
                    archiveNameHint.endsWith(".txz", ignoreCase = true) -> XZCompressorInputStream(rawBis)
                archiveNameHint.endsWith(".tar.zst", ignoreCase = true) -> ZstdCompressorInputStream(rawBis)
                archiveNameHint.endsWith(".tar.gz", ignoreCase = true) ||
                    archiveNameHint.endsWith(".tgz", ignoreCase = true) -> GzipCompressorInputStream(rawBis)
                else -> rawBis
            }
            TarArchiveInputStream(decompressed).use { tais ->
                extractTarStream(tais, destDir, stripComponents, onProgress)
            }
        }
    }

    private fun extractTarStream(
        tais: TarArchiveInputStream,
        destDir: File,
        stripComponents: Int,
        onProgress: ((String) -> Unit)? = null,
    ) {
        val rootCanonFile = destDir.canonicalFile
        val canonicalRoot = rootCanonFile.path
        val deferredLinks = ArrayList<Pair<File, String>>()
        val buf = ByteArray(64 * 1024)
        var entryCount = 0

        var entry: TarArchiveEntry? = tais.nextEntry
        while (entry != null) {
            val rawName = entry.name.replace('\\', '/')
            if (rawName.startsWith("/")) {
                throw SecurityException("Blocked absolute archive path: ${entry.name}")
            }
            var relPath = rawName
            while (relPath.startsWith("./")) {
                relPath = relPath.removePrefix("./")
            }
            if (stripComponents > 0 && relPath.isNotEmpty()) {
                val parts = relPath.split('/').filter { it.isNotEmpty() }
                relPath = if (parts.size <= stripComponents) {
                    ""
                } else {
                    parts.drop(stripComponents).joinToString("/")
                }
            }
            if (relPath.isEmpty()) {
                entry = tais.nextEntry
                continue
            }
            val normalizedRel = Paths.get(relPath).normalize()
            if (normalizedRel.isAbsolute || normalizedRel.startsWith("..")) {
                throw SecurityException("Blocked archive path traversal: ${entry.name}")
            }
            val cleanRel = normalizedRel.toString().replace('\\', '/')
            if (cleanRel.isEmpty() || cleanRel == ".") {
                entry = tais.nextEntry
                continue
            }

            val outFile = File(rootCanonFile, cleanRel)
            val parentCanon = outFile.parentFile?.canonicalPath ?: canonicalRoot
            val outCanon = outFile.canonicalPath
            if ((parentCanon != canonicalRoot && !parentCanon.startsWith(canonicalRoot + File.separator)) ||
                (outCanon != canonicalRoot && !outCanon.startsWith(canonicalRoot + File.separator))
            ) {
                throw SecurityException("Blocked archive path traversal: ${entry.name}")
            }

            when {
                entry.isDirectory -> {
                    outFile.mkdirs()
                }
                entry.isSymbolicLink -> {
                    val linkTarget = entry.linkName
                    if (linkTarget.startsWith("/") || linkTarget.startsWith("\\")) {
                        throw SecurityException("Blocked absolute symlink target: ${entry.name} -> $linkTarget")
                    }
                    val targetCanon = File(outFile.parentFile ?: rootCanonFile, linkTarget).canonicalPath
                    if (targetCanon != canonicalRoot && !targetCanon.startsWith(canonicalRoot + File.separator)) {
                        throw SecurityException("Blocked symlink escape: ${entry.name} -> $linkTarget")
                    }
                    outFile.parentFile?.mkdirs()
                    val outPath = outFile.toPath()
                    if (Files.isSymbolicLink(outPath)) {
                        runCatching { Files.deleteIfExists(outPath) }
                    } else if (outFile.exists()) {
                        outFile.deleteRecursively()
                    }
                    createSymlink(outFile, linkTarget)
                }
                entry.isLink -> {
                    val rawLink = entry.linkName.replace('\\', '/')
                    if (rawLink.startsWith("/")) {
                        throw SecurityException("Blocked absolute hardlink target: ${entry.name}")
                    }
                    val trimmedLink = generateSequence(rawLink) {
                        if (it.startsWith("./")) it.removePrefix("./") else null
                    }.last()
                    val linkRel = if (stripComponents > 0) {
                        val parts = trimmedLink.split('/').filter { it.isNotEmpty() }
                        if (parts.size <= stripComponents) "" else parts.drop(stripComponents).joinToString("/")
                    } else {
                        trimmedLink
                    }
                    val normLink = if (linkRel.isNotEmpty()) Paths.get(linkRel).normalize() else null
                    if (normLink != null && (normLink.isAbsolute || normLink.startsWith(".."))) {
                        throw SecurityException("Blocked hardlink traversal: ${entry.name}")
                    }
                    val cleanLink = normLink?.toString()?.replace('\\', '/') ?: ""
                    if (cleanLink.isNotEmpty() && cleanLink != ".") {
                        deferredLinks += outFile to cleanLink
                    }
                }
                entry.isFile -> {
                    outFile.parentFile?.mkdirs()
                    if (outFile.exists() || Files.isSymbolicLink(outFile.toPath())) {
                        outFile.delete()
                    }
                    FileOutputStream(outFile).use { fos ->
                        var read: Int
                        while (tais.read(buf).also { read = it } > 0) {
                            fos.write(buf, 0, read)
                        }
                    }
                    val mode = entry.mode and 0b111_111_111
                    val executable = (mode and 0b001_000_000) != 0 ||
                        cleanRel.startsWith("bin/") ||
                        cleanRel.endsWith(".so") ||
                        cleanRel.contains(".so.")
                    setFileMode(outFile, executable)
                }
            }

            entryCount++
            if (onProgress != null && entryCount % 1500 == 0) {
                onProgress("Extracted $entryCount files...")
            }
            entry = tais.nextEntry
        }

        for ((outFile, linkRel) in deferredLinks) {
            val target = File(rootCanonFile, linkRel)
            val targetCanon = target.canonicalPath
            val outCanon = outFile.canonicalPath
            if ((targetCanon != canonicalRoot && !targetCanon.startsWith(canonicalRoot + File.separator)) ||
                (outCanon != canonicalRoot && !outCanon.startsWith(canonicalRoot + File.separator))
            ) {
                continue
            }
            if (!target.exists()) continue
            outFile.parentFile?.mkdirs()
            if (outFile.exists() || Files.isSymbolicLink(outFile.toPath())) {
                outFile.delete()
            }
            // Android untrusted_app SELinux blocks hardlinks (EACCES) on app_data_file; copy as fallback.
            runCatching {
                Os.link(target.absolutePath, outFile.absolutePath)
            }.onFailure {
                target.copyTo(outFile, overwrite = true)
                val isExec = runCatching { (Os.stat(target.absolutePath).st_mode and 0b001_000_000) != 0 }
                    .getOrElse { target.canExecute() }
                setFileMode(outFile, isExec)
            }
        }
    }

    fun downloadFile(urlStr: String, dst: File) {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = true
            connectTimeout = 20_000
            readTimeout = 120_000
            setRequestProperty("User-Agent", "OBDWine-Android/1.0")
        }
        try {
            conn.connect()
            val code = conn.responseCode
            if (code !in 200..299) {
                error("HTTP $code downloading $urlStr")
            }
            dst.parentFile?.mkdirs()
            conn.inputStream.use { input ->
                FileOutputStream(dst).use { output ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        output.write(buf, 0, n)
                    }
                }
            }
        } finally {
            conn.disconnect()
        }
    }

    fun downloadText(urlStr: String): String {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = true
            connectTimeout = 15_000
            readTimeout = 30_000
            setRequestProperty("User-Agent", "OBDWine-Android/1.0")
        }
        return try {
            conn.connect()
            val code = conn.responseCode
            if (code !in 200..299) {
                error("HTTP $code reading $urlStr")
            }
            conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    fun sha256File(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(64 * 1024)
        FileInputStream(file).use { fis ->
            while (true) {
                val n = fis.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(Locale.US, it) }
    }

    fun isWineProcessCmdline(
        cmdline: String,
        exePath: String,
        wineDirPath: String,
        prefixDirPath: String = "",
    ): Boolean {
        val normalizedWineDir = wineDirPath.trimEnd('/')
        if (normalizedWineDir.isNotEmpty()) {
            if (exePath == normalizedWineDir || exePath.startsWith("$normalizedWineDir/")) {
                return true
            }
            if (cmdline.contains(normalizedWineDir)) {
                return true
            }
        }
        val hasWineMarker = WINE_PROCESS_MARKERS.any { cmdline.contains(it, ignoreCase = true) }
        if (!hasWineMarker) return false
        val normalizedPrefix = prefixDirPath.trimEnd('/')
        return normalizedPrefix.isEmpty() ||
            cmdline.contains(normalizedPrefix) ||
            cmdline.contains("vagwine") ||
            cmdline.contains("wine-tmp")
    }

    data class DeduplicateStats(val linkedFiles: Int, val bytesSaved: Long)

    fun deduplicatePrefixDlls(
        wineDir: File,
        prefixDir: File,
        onLog: (String) -> Unit,
    ): DeduplicateStats {
        val pairs = listOf(
            File(prefixDir, "drive_c/windows/system32") to File(wineDir, "lib/wine/aarch64-windows"),
            File(prefixDir, "drive_c/windows/syswow64") to File(wineDir, "lib/wine/i386-windows"),
        )
        var linked = 0
        var saved = 0L
        for ((prefixSubdir, winePeDir) in pairs) {
            if (!prefixSubdir.isDirectory || !winePeDir.isDirectory) continue
            val peByLowerName = HashMap<String, File>(512)
            winePeDir.listFiles()?.forEach { candidate ->
                val path = candidate.toPath()
                if (!Files.isSymbolicLink(path) && candidate.isFile && candidate.length() > 0L) {
                    peByLowerName[candidate.name.lowercase(Locale.US)] = candidate
                }
            }
            if (peByLowerName.isEmpty()) continue

            prefixSubdir.listFiles()?.forEach { dst ->
                val dstPath = dst.toPath()
                if (Files.isSymbolicLink(dstPath) || !dst.isFile) return@forEach
                val len = dst.length()
                if (len <= 0L) return@forEach
                val src = peByLowerName[dst.name.lowercase(Locale.US)] ?: return@forEach
                if (src.length() != len || !filesEqual(src, dst)) return@forEach

                val tmpLink = File(dst.parentFile, ".${dst.name}.${System.nanoTime()}.vaglink")
                val swapped = runCatching {
                    Files.deleteIfExists(tmpLink.toPath())
                    createSymlink(tmpLink, src.absolutePath)
                    runCatching {
                        Os.rename(tmpLink.absolutePath, dst.absolutePath)
                    }.getOrElse {
                        Files.move(
                            tmpLink.toPath(),
                            dst.toPath(),
                            java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                            java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                        )
                    }
                    true
                }.getOrDefault(false)
                if (!swapped) {
                    runCatching { Files.deleteIfExists(tmpLink.toPath()) }
                } else {
                    linked++
                    saved += len
                }
            }
        }
        if (linked > 0) {
            onLog("[storage] Symlink-deduplicated $linked Windows DLL/EXE files (reclaimed ${saved / (1024 * 1024)} MB)")
        }
        return DeduplicateStats(linked, saved)
    }

    private fun filesEqual(a: File, b: File): Boolean {
        val len = a.length()
        if (len != b.length()) return false
        val bufA = ByteArray(64 * 1024)
        val bufB = ByteArray(64 * 1024)
        FileInputStream(a).use { fisA ->
            FileInputStream(b).use { fisB ->
                while (true) {
                    val nA = fisA.read(bufA)
                    val nB = fisB.read(bufB)
                    if (nA != nB) return false
                    if (nA <= 0) return true
                    for (i in 0 until nA) {
                        if (bufA[i] != bufB[i]) return false
                    }
                }
            }
        }
    }

    fun cleanupDownloadCache(context: Context, onLog: (String) -> Unit): Long {
        val dlCache = File(context.filesDir, "dl-cache")
        if (!dlCache.isDirectory) return 0L
        var freed = 0L
        dlCache.listFiles()?.forEach { file ->
            if (file.isFile && (file.name.endsWith(".tar.xz", ignoreCase = true) || file.name.endsWith(".part", ignoreCase = true))) {
                val len = file.length()
                if (runCatching { file.delete() }.getOrDefault(false)) {
                    freed += len
                }
            }
        }
        if (freed > 0L) {
            onLog("[storage] Removed cached runtime archive (${freed / (1024 * 1024)} MB freed)")
        }
        return freed
    }

    private fun directorySizeBytes(root: File): Long {
        if (!root.isDirectory) return 0L
        var total = 0L
        val stack = ArrayDeque<File>()
        stack.addLast(root)
        while (stack.isNotEmpty()) {
            val dir = stack.removeLast()
            val children = dir.listFiles() ?: continue
            for (child in children) {
                if (Files.isSymbolicLink(child.toPath())) continue
                if (child.isDirectory) {
                    stack.addLast(child)
                } else if (child.isFile) {
                    total += child.length()
                }
            }
        }
        return total
    }

    private fun deleteTreeMeasuringBytes(entry: File): Long {
        if (Files.isSymbolicLink(entry.toPath())) {
            runCatching { Files.deleteIfExists(entry.toPath()) }
            return 0L
        }
        if (entry.isFile) {
            val len = entry.length()
            return if (runCatching { entry.delete() }.getOrDefault(false)) len else 0L
        }
        if (!entry.isDirectory) return 0L
        val size = directorySizeBytes(entry)
        return if (runCatching { entry.deleteRecursively() }.getOrDefault(false)) size else 0L
    }

    private fun clearDirectoryContents(dir: File): Long {
        if (!dir.isDirectory) return 0L
        var freed = 0L
        dir.listFiles()?.forEach { child ->
            freed += deleteTreeMeasuringBytes(child)
        }
        return freed
    }

    fun cleanupCachesAndTemp(
        context: Context,
        wineDir: File,
        prefixDir: File,
        appDir: File,
        onLog: (String) -> Unit,
    ): Long {
        var freed = 0L
        val dirsToClear = listOf(
            File(context.cacheDir, "vcds-installer"),
            File(context.cacheDir, "vagwine-helper-stage"),
            File(context.cacheDir, "vagwine-runtime-import"),
            File(context.filesDir, "dl-cache"),
            File(context.filesDir, "wine-tmp"),
            File(context.filesDir, "fex-cache"),
        )
        for (dir in dirsToClear) {
            freed += clearDirectoryContents(dir)
        }
        if (appDir.isDirectory) {
            appDir.listFiles()?.forEach { child ->
                if (child.name == ".vagwine-nsis-stage" ||
                    (child.isFile && child.name.endsWith(".vagtmp", ignoreCase = true))
                ) {
                    freed += deleteTreeMeasuringBytes(child)
                }
            }
        }
        if (wineDir.isDirectory && prefixDir.isDirectory) {
            freed += deduplicatePrefixDlls(wineDir, prefixDir, onLog).bytesSaved
        }
        val mb = freed / (1024 * 1024)
        onLog("[storage] Cleaned caches and temporary files ($mb MB reclaimed)")
        return freed
    }

    fun cleanInstalledAppFiles(
        appDir: File,
        keepHelpers: Boolean,
        onLog: (String) -> Unit,
        excludeNames: Set<String> = emptySet(),
    ): Long {
        if (!appDir.isDirectory) return 0L
        val protectedTopDirs = setOf(
            "drive_c",
            "program files",
            "program files (x86)",
            "windows",
            "users",
            "ross-tech",
            "apps",
            "wine-prefix",
            "files",
        )
        if (appDir.name.lowercase(Locale.US) in protectedTopDirs ||
            (File(appDir, "windows").isDirectory && File(appDir, "users").isDirectory)
        ) {
            onLog("[storage] Refused to clean protected top-level directory: ${appDir.absolutePath}")
            return 0L
        }
        val protectedExactLower = setOf(
            "vcds.cfg",
            "myautoscan.txt",
            "debug",
            "logs",
            "scans",
        )
        val excludedLower = excludeNames.mapTo(HashSet()) { it.lowercase(Locale.US) }
        var freed = 0L
        appDir.listFiles()?.forEach { entry ->
            val lower = entry.name.lowercase(Locale.US)
            if (lower in excludedLower || lower in protectedExactLower) return@forEach
            if (keepHelpers && entry.isDirectory && lower == "viiplusloader") return@forEach
            if (keepHelpers && entry.isFile && isHelperExeName(entry.name)) return@forEach
            if (entry.isDirectory && lower == "labels") {
                entry.listFiles()?.forEach { sub ->
                    if (sub.name.equals("User", ignoreCase = true)) return@forEach
                    freed += deleteTreeMeasuringBytes(sub)
                }
                if (entry.listFiles().isNullOrEmpty()) {
                    runCatching { entry.delete() }
                }
                return@forEach
            }
            freed += deleteTreeMeasuringBytes(entry)
        }
        if (freed > 0L) {
            val action = if (keepHelpers) "Pruned stale app files before install" else "Removed installed app files (logs and config kept)"
            onLog("[storage] $action (${freed / (1024 * 1024)} MB reclaimed)")
        }
        return freed
    }

    fun computeAppStorageBytes(context: Context): Long =
        directorySizeBytes(context.filesDir) + directorySizeBytes(context.cacheDir)

    private val PASS_THRU_FUNC_LIB_REGEX = Regex("^\"functionlibrary\"\\s*=\\s*\"(.*)\"\\s*$", RegexOption.IGNORE_CASE)
    private val WINDOWS_DRIVE_C_PATH_REGEX = Regex("^[cC]:[\\\\/](.+)$")

    private fun unescapeRegStringValue(raw: String): String {
        val sb = StringBuilder(raw.length)
        var i = 0
        while (i < raw.length) {
            val ch = raw[i]
            if (ch == '\\' && i + 1 < raw.length) {
                val next = raw[i + 1]
                if (next == '\\' || next == '"') {
                    sb.append(next)
                    i += 2
                    continue
                }
            }
            sb.append(ch)
            i++
        }
        return sb.toString()
    }

    internal fun parsePassThruFunctionLibraries(systemRegContent: String): List<String> {
        val result = LinkedHashSet<String>()
        var inPassThruSection = false
        for (rawLine in systemRegContent.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith(";") || line.startsWith("#")) continue
            if (line.startsWith("[")) {
                val closeIdx = line.indexOf(']')
                if (closeIdx > 1) {
                    val section = line.substring(1, closeIdx)
                        .replace("\\\\", "\\")
                        .lowercase(Locale.US)
                    inPassThruSection = section.contains("\\passthrusupport.04.04\\") ||
                        section.contains("\\passthrusupport.05.00\\") ||
                        section.startsWith("passthrusupport.04.04\\") ||
                        section.startsWith("passthrusupport.05.00\\")
                } else {
                    inPassThruSection = false
                }
                continue
            }
            if (!inPassThruSection) continue
            val match = PASS_THRU_FUNC_LIB_REGEX.matchEntire(line) ?: continue
            val unescaped = unescapeRegStringValue(match.groupValues[1]).trim()
            if (unescaped.isNotEmpty()) {
                result += unescaped
            }
        }
        return result.toList()
    }

    internal fun discoverPassThruDriverDirs(prefixDir: File): List<File> {
        val systemReg = File(prefixDir, "system.reg")
        if (!systemReg.isFile) return emptyList()
        val driveC = File(prefixDir, "drive_c")
        val driveCCanon = runCatching { driveC.canonicalPath }.getOrNull() ?: return emptyList()
        val content = runCatching { systemReg.readText(Charsets.UTF_8) }.getOrNull() ?: return emptyList()
        val seen = HashSet<String>()
        val dirs = mutableListOf<File>()
        for (libPath in parsePassThruFunctionLibraries(content)) {
            val match = WINDOWS_DRIVE_C_PATH_REGEX.matchEntire(libPath) ?: continue
            val rawParts = match.groupValues[1].split('\\', '/')
            if (rawParts.size < 2) continue
            val dirSegments = rawParts.dropLast(1)
            if (dirSegments.any { it.isBlank() || it == "." || it == ".." }) continue
            var cur: File? = driveC
            for (seg in dirSegments) {
                cur = cur?.listFiles()?.firstOrNull {
                    it.isDirectory && it.name.equals(seg, ignoreCase = true)
                }
                if (cur == null) break
            }
            val resolved = cur ?: continue
            val canon = runCatching { resolved.canonicalPath }.getOrNull() ?: continue
            if (!canon.startsWith(driveCCanon + File.separator)) continue
            val relLower = canon.substring(driveCCanon.length + 1).replace('\\', '/').lowercase(Locale.US)
            if (relLower == "windows/system32" || relLower == "windows/syswow64") continue
            if (seen.add(canon)) {
                dirs += resolved
            }
        }
        return dirs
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
