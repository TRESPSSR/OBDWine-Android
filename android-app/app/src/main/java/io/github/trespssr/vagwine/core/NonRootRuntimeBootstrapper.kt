package io.github.trespssr.vagwine.core

import android.content.Context
import android.system.Os
import io.github.trespssr.vagwine.model.AppInstallSummary
import io.github.trespssr.vagwine.model.AppSettings
import java.io.BufferedInputStream
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.apache.commons.compress.archivers.ar.ArArchiveInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import org.apache.commons.compress.compressors.xz.XZCompressorInputStream
import org.apache.commons.compress.compressors.zstandard.ZstdCompressorInputStream

object NonRootRuntimeBootstrapper {
    const val DEBIAN_ROOTFS_URL =
        "https://raw.githubusercontent.com/debuerreotype/docker-debian-artifacts/dist-arm64v8/bookworm/slim/oci/blobs/rootfs.tar.gz"
    const val DEBIAN_PACKAGES_URL =
        "https://deb.debian.org/debian/dists/bookworm/main/binary-arm64/Packages.gz"
    const val DEBIAN_MIRROR_BASE = "https://deb.debian.org/debian/"
    const val BOX64_REPO_BASE = "https://ryanfortner.github.io/box64-debs/debian/"
    const val BOX64_PACKAGES_URL = "${BOX64_REPO_BASE}Packages"
    const val WINE_SUMS_URL =
        "https://github.com/Kron4ek/Wine-Builds/releases/download/11.18/sha256sums.txt"
    const val WINE_TAR_NAME = "wine-11.18-staging-amd64-wow64.tar.xz"
    const val WINE_TAR_URL =
        "https://github.com/Kron4ek/Wine-Builds/releases/download/11.18/$WINE_TAR_NAME"
    const val PINNED_WINE_SHA256 =
        "15f312effe798838d4877a37126509618b3f98759744b37aeda0c6f55875d99a"

    private val SEED_PACKAGES = listOf(
        "libx11-6",
        "libxext6",
        "libxrender1",
        "libxcursor1",
        "libxi6",
        "libxrandr2",
        "libfreetype6",
        "libfontconfig1",
        "libgnutls30",
        "libusb-1.0-0",
        "ca-certificates",
        "xz-utils",
        "p7zip-full",
        "xkb-data",
    )

    private val IGNORED_DEPS = setOf(
        "libc6",
        "libc-bin",
        "debconf",
        "debconf-2.0",
        "ucf",
        "perl",
        "perl-base",
        "systemd",
        "udev",
        "libudev1",
        "base-files",
        "base-passwd",
        "dpkg",
        "adduser",
    )

    fun resolveBox64Binary(rootfs: File): File? =
        listOf(
            File(rootfs, "usr/local/bin/box64"),
            File(rootfs, "usr/bin/box64"),
        ).firstOrNull { it.isFile && it.canExecute() }

    fun resolveLdLinux(rootfs: File): File? =
        listOf(
            File(rootfs, "lib/aarch64-linux-gnu/ld-linux-aarch64.so.1"),
            File(rootfs, "usr/lib/aarch64-linux-gnu/ld-linux-aarch64.so.1"),
        ).firstOrNull { it.exists() }

    fun isRuntimeReady(context: Context, settings: AppSettings): Boolean {
        val rootfs = File(settings.effectiveRootfsPath(context))
        val wineBin = File(rootfs, "${settings.wineDir.trimStart('/')}/bin/wine")
        return resolveLdLinux(rootfs) != null &&
            resolveBox64Binary(rootfs) != null &&
            wineBin.isFile && wineBin.canExecute()
    }

    fun resolveVcdsDir(rootfs: File, settings: AppSettings): File {
        val prefixRel = settings.winePrefix.trimStart('/')
        val rossRoot = File(rootfs, "$prefixRel/drive_c/Ross-Tech")
        val defaultDir = File(rossRoot, "VCDS")
        if (!rossRoot.isDirectory) return defaultDir

        val candidates = rossRoot.listFiles()
            ?.filter { it.isDirectory && hasVcdsExe(it) }
            .orEmpty()
        if (candidates.isEmpty()) return defaultDir

        return candidates.maxByOrNull { dir ->
            val primary = findCaseInsensitive(dir, "VCDS.exe")
            val backup = findCaseInsensitive(dir, "VCDS.exeL")
            maxOf(primary?.lastModified() ?: 0L, backup?.lastModified() ?: 0L)
        } ?: defaultDir
    }

    fun inspectNonRootInstall(context: Context, settings: AppSettings): AppInstallSummary {
        val rootfs = File(settings.effectiveRootfsPath(context))
        if (!isRuntimeReady(context, settings)) {
            return AppInstallSummary(rootfsPresent = false)
        }
        val prefixRel = settings.winePrefix.trimStart('/')
        val appDirFile = resolveVcdsDir(rootfs, settings)
        val appRelDir = "/${appDirFile.relativeTo(rootfs).path}"
        val hidHelperDirs = listOf(
            File(rootfs, "$prefixRel/drive_c/Program Files (x86)/VIIPlusLoader"),
            File(rootfs, "$prefixRel/drive_c/Program Files/VIIPlusLoader"),
            File(rootfs, "$prefixRel/drive_c/VIIPlusLoader"),
            appDirFile,
        )
        val primaryExeFile = findCaseInsensitive(appDirFile, "VCDS.exe")
        val backupExeFile = findCaseInsensitive(appDirFile, "VCDS.exeL")
        val parsedExe = (primaryExeFile ?: backupExeFile)?.let { PeHeaderParser.parseEntryPage(it) }
        val installerFile = appDirFile.listFiles()
            ?.firstOrNull { file ->
                file.isFile &&
                    file.name.endsWith(".exe", ignoreCase = true) &&
                    file.name.contains("installer", ignoreCase = true)
            }
        return AppInstallSummary(
            rootfsPresent = true,
            appDir = appRelDir,
            hasPrimaryExe = primaryExeFile != null,
            hasBackupExe = backupExeFile != null,
            hasSerialHelper = findCaseInsensitive(appDirFile, "VCDSLoader.exe") != null,
            hasHidHelper = hidHelperDirs.any { findCaseInsensitive(it, "VIIPlusLoader.exe") != null },
            primaryExeIs64Bit = parsedExe?.is64Bit ?: false,
            bundledInstallerPath = installerFile?.absolutePath ?: "",
        )
    }

    fun extractShims(context: Context, rootfs: File) {
        extractShimsToDir(context, File(rootfs, "opt/vagwine-shims"))
        extractLocaleAssets(context, File(rootfs, "usr/lib/locale"))
    }

    fun extractShimsToDir(context: Context, shimsBase: File) {
        for (abi in listOf("x86_64", "aarch64", "win32", "win64")) {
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

    private fun extractLocaleAssets(context: Context, localeRoot: File) {
        val topEntries = runCatching { context.assets.list("shims/locales").orEmpty().toList() }
            .getOrDefault(emptyList())
        if (topEntries.isEmpty()) return
        extractAssetTree(context, "shims/locales", localeRoot)
    }

    private fun extractAssetTree(context: Context, assetPath: String, dstDir: File) {
        val entries = runCatching { context.assets.list(assetPath).orEmpty().toList() }
            .getOrDefault(emptyList())
        if (entries.isEmpty()) return
        dstDir.mkdirs()
        for (entry in entries) {
            val childAsset = "$assetPath/$entry"
            val grandChildren = runCatching { context.assets.list(childAsset).orEmpty().toList() }
                .getOrDefault(emptyList())
            val dstEntry = File(dstDir, entry)
            if (grandChildren.isNotEmpty()) {
                extractAssetTree(context, childAsset, dstEntry)
            } else {
                val bytes = context.assets.open(childAsset).use { it.readBytes() }
                writeBytesAtomicallyIfChanged(dstEntry, bytes, executable = false)
            }
        }
    }

    suspend fun ensureXkbDataAvailable(
        context: Context,
        onLog: (String) -> Unit,
    ): File? = withContext(Dispatchers.IO) {
        val candidates = listOf(
            File(context.filesDir, "xkb"),
            File(context.filesDir, "rootfs/usr/share/X11/xkb"),
        )
        candidates.firstOrNull { File(it, "rules").isDirectory }?.let { return@withContext it }

        val dlCache = File(context.cacheDir, "vcds-xkb-dl").apply {
            deleteRecursively()
            mkdirs()
        }
        return@withContext try {
            onLog("Downloading XKB keyboard layout data (xkb-data)...")
            val pkgIndexGz = File(dlCache, "bookworm-Packages.gz")
            downloadFile(DEBIAN_PACKAGES_URL, pkgIndexGz)
            val index = parseDebianPackagesIndex(GzipCompressorInputStream(BufferedInputStream(FileInputStream(pkgIndexGz))))
            pkgIndexGz.delete()

            val meta = index["xkb-data"] ?: error("xkb-data not found in Debian Bookworm Packages index")
            val debFile = File(dlCache, "xkb-data.deb")
            downloadFile(DEBIAN_MIRROR_BASE + meta.filename, debFile)
            if (meta.sha256.isNotEmpty()) {
                val got = sha256File(debFile)
                if (!got.equals(meta.sha256, ignoreCase = true)) {
                    error("xkb-data SHA-256 mismatch: $got != ${meta.sha256}")
                }
            }
            val stageRoot = File(dlCache, "extracted").apply { mkdirs() }
            extractDebArchive(debFile, stageRoot)
            debFile.delete()

            val extractedXkb = File(stageRoot, "usr/share/X11/xkb")
            if (!File(extractedXkb, "rules").isDirectory) {
                error("Extracted xkb-data package missing usr/share/X11/xkb/rules")
            }
            val destXkb = File(context.filesDir, "xkb")
            destXkb.deleteRecursively()
            extractedXkb.copyRecursively(destXkb, overwrite = true)
            setWorldReadableTree(destXkb)
            onLog("Installed XKB keyboard data into ${destXkb.absolutePath}")
            destXkb
        } catch (t: Throwable) {
            onLog("Failed to fetch xkb-data: ${t.message}")
            null
        } finally {
            dlCache.deleteRecursively()
        }
    }

    private fun setWorldReadableTree(root: File) {
        if (!root.exists()) return
        if (root.isDirectory) {
            chmodPath(root, 0b111_101_101)
            root.listFiles()?.forEach { setWorldReadableTree(it) }
        } else {
            chmodPath(root, 0b110_100_100)
        }
    }

    fun ensureHostsAndResolvConf(rootfs: File, allowNet: Boolean) {
        val etcDir = File(rootfs, "etc").apply { mkdirs() }
        val resolv = File(etcDir, "resolv.conf")
        if (!resolv.exists()) {
            writeBytesAtomicallyIfChanged(
                resolv,
                "nameserver 1.1.1.1\nnameserver 8.8.8.8\n".toByteArray(Charsets.UTF_8),
                executable = false,
            )
        }
        val hosts = File(etcDir, "hosts")
        val sb = StringBuilder("127.0.0.1 localhost\n::1 localhost\n")
        if (!allowNet) {
            sb.append("# BEGIN VCDS-TERMUX-BLOCK\n")
            for (d in OfflineHostFilter.BLOCKED_DOMAINS) {
                sb.append("0.0.0.0 ").append(d).append('\n')
                sb.append(":: ").append(d).append('\n')
            }
            sb.append("# END VCDS-TERMUX-BLOCK\n")
        }
        writeBytesAtomicallyIfChanged(
            hosts,
            sb.toString().toByteArray(Charsets.UTF_8),
            executable = false,
        )
    }

    internal fun writeBytesAtomicallyIfChanged(
        target: File,
        bytes: ByteArray,
        executable: Boolean,
    ): Boolean {
        if (target.isFile && target.length() == bytes.size.toLong() &&
            runCatching { target.readBytes().contentEquals(bytes) }.getOrDefault(false)
        ) {
            if (executable && !target.canExecute()) {
                target.setReadable(true, false)
                target.setWritable(true, true)
                target.setExecutable(true, false)
                chmodPath(target, 0b111_101_101)
            }
            return false
        }

        val parent = target.parentFile ?: error("Missing parent for ${target.absolutePath}")
        parent.mkdirs()
        val tmp = File(parent, "${target.name}.vcds-tmp-${System.nanoTime()}")
        var moved = false
        try {
            tmp.writeBytes(bytes)
            tmp.setReadable(true, false)
            tmp.setWritable(true, true)
            tmp.setExecutable(executable, false)
            chmodPath(tmp, if (executable) 0b111_101_101 else 0b110_100_100)
            try {
                Files.move(
                    tmp.toPath(),
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                try {
                    Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
                } catch (_: Throwable) {
                    if (!tmp.renameTo(target)) {
                        error("Failed to atomically replace ${target.absolutePath}")
                    }
                }
            }
            moved = true
            return true
        } finally {
            if (!moved) {
                runCatching { tmp.delete() }
            }
        }
    }

    internal fun isWinePrefixReady(prefixHost: File): Boolean {
        val systemReg = File(prefixHost, "system.reg")
        val kernel32 = File(prefixHost, "drive_c/windows/system32/kernel32.dll")
        return systemReg.isFile && systemReg.length() > 4096L && kernel32.isFile
    }

    internal fun ensureDosDevicesLinks(prefixHost: File) {
        File(prefixHost, "drive_c").mkdirs()
        val dosDevices = File(prefixHost, "dosdevices").apply { mkdirs() }
        val links = listOf(
            "c:" to "../drive_c",
            "z:" to "/",
        )
        for ((name, target) in links) {
            val linkPath = File(dosDevices, name).toPath()
            if (!Files.exists(linkPath, LinkOption.NOFOLLOW_LINKS)) {
                runCatching { Files.createSymbolicLink(linkPath, Paths.get(target)) }
            }
        }
    }

    suspend fun bootstrapFromNetwork(
        context: Context,
        settings: AppSettings,
        onProgress: (String) -> Unit,
        onLog: (String) -> Unit,
    ): Boolean = withContext(Dispatchers.IO) {
        val rootfs = File(settings.effectiveRootfsPath(context)).apply { mkdirs() }
        val dlCache = File(context.cacheDir, "vcds-bootstrap").apply { mkdirs() }
        try {
            extractShims(context, rootfs)

            // 1. Debian Bookworm slim ARM64 base rootfs
            if (resolveLdLinux(rootfs) == null) {
                onProgress("Downloading Debian Bookworm ARM64 rootfs...")
                onLog("Downloading $DEBIAN_ROOTFS_URL")
                val baseTar = File(dlCache, "debian-bookworm-arm64.tar.gz")
                downloadFile(DEBIAN_ROOTFS_URL, baseTar)
                onProgress("Extracting Debian ARM64 rootfs...")
                extractTarArchive(baseTar, rootfs, stripComponents = 0, forceExecDirs = true)
                baseTar.delete()
            }
            File(rootfs, "tmp").mkdirs()
            File(rootfs, "tmp/shm").mkdirs()
            File(rootfs, "root").mkdirs()
            ensureHostsAndResolvConf(rootfs, settings.allowNet)

            // 2. Minimal Bookworm runtime .deb packages for Box64 + Wine 11.18
            onProgress("Resolving Debian ARM64 Wine runtime packages...")
            installMinimalBookwormLibs(dlCache, rootfs, onProgress, onLog)
            GlibcSeccompPatcher.ensureRootfsPatched(rootfs, onLog)

            // 3. box64-android (fallback box64)
            if (resolveBox64Binary(rootfs) == null) {
                onProgress("Downloading box64-android...")
                installBox64Package(dlCache, rootfs, onLog)
            }

            // 4. Kron4ek Wine 11.18 WoW64 (SHA-256 verified)
            val wineTarget = File(rootfs, settings.wineDir.trimStart('/'))
            val wineBin = File(wineTarget, "bin/wine")
            if (!wineBin.isFile) {
                onProgress("Downloading Wine 11.18 WoW64...")
                val sumsText = runCatching { downloadText(WINE_SUMS_URL) }.getOrNull()
                if (sumsText != null && !sumsText.contains(PINNED_WINE_SHA256, ignoreCase = true)) {
                    onLog("WARNING: Upstream sha256sums.txt did not match pinned $PINNED_WINE_SHA256; enforcing pinned SHA-256")
                }
                val wineTar = File(dlCache, WINE_TAR_NAME)
                downloadFile(WINE_TAR_URL, wineTar)
                val actualSha = sha256File(wineTar)
                if (!actualSha.equals(PINNED_WINE_SHA256, ignoreCase = true)) {
                    onLog("ERROR: Wine tarball SHA-256 mismatch: $actualSha != $PINNED_WINE_SHA256")
                    return@withContext false
                }
                onProgress("Extracting Kron4ek Wine 11.18...")
                wineTarget.mkdirs()
                extractTarArchive(wineTar, wineTarget, stripComponents = 1, forceExecDirs = true)
                wineTar.delete()
                onLog("Installed Kron4ek Wine 11.18 (SHA-256 verified)")
            }

            // 5. Initialize Wine prefix cleanly without root
            onProgress("Initializing Wine 11.18 prefix...")
            val initOk = initializeWinePrefix(context, settings, onLog)
            onProgress(if (initOk) "Runtime ready" else "Runtime installed (prefix init warning)")
            initOk
        } catch (t: Throwable) {
            onLog("Bootstrap failed: ${t.message}")
            false
        } finally {
            dlCache.deleteRecursively()
        }
    }

    suspend fun importArchiveIntoRootfs(
        context: Context,
        archiveFile: File,
        rootfs: File,
        onLog: (String) -> Unit,
    ): Boolean = withContext(Dispatchers.IO) {
        try {
            rootfs.mkdirs()
            onLog("Extracting archive into ${rootfs.absolutePath}...")
            extractTarArchive(archiveFile, rootfs, stripComponents = 0, forceExecDirs = true)
            extractShims(context, rootfs)
            GlibcSeccompPatcher.ensureRootfsPatched(rootfs, onLog)
            ensureHostsAndResolvConf(rootfs, allowNet = false)
            onLog("Archive extracted successfully into ${rootfs.absolutePath}")
            true
        } catch (t: Throwable) {
            onLog("Archive extraction failed: ${t.message}")
            false
        }
    }

    private fun installMinimalBookwormLibs(
        dlCache: File,
        rootfs: File,
        onProgress: (String) -> Unit,
        onLog: (String) -> Unit,
    ) {
        val pkgIndexGz = File(dlCache, "bookworm-Packages.gz")
        downloadFile(DEBIAN_PACKAGES_URL, pkgIndexGz)
        val index = parseDebianPackagesIndex(GzipCompressorInputStream(BufferedInputStream(FileInputStream(pkgIndexGz))))
        pkgIndexGz.delete()

        val queue = ArrayDeque<String>()
        val selected = linkedMapOf<String, DebPackageMeta>()
        queue.addAll(SEED_PACKAGES)

        while (queue.isNotEmpty() && selected.size < 120) {
            val name = queue.removeFirst()
            if (name in selected || name in IGNORED_DEPS) continue
            val meta = index[name] ?: continue
            selected[name] = meta
            for (dep in meta.depends) {
                if (dep !in selected && dep !in IGNORED_DEPS && index.containsKey(dep)) {
                    queue.addLast(dep)
                }
            }
        }

        val markerDir = File(rootfs, ".vcds-deb-installed").apply { mkdirs() }
        val toInstall = selected.values.filter { !File(markerDir, it.packageName).exists() }
        onLog("Selected ${selected.size} minimal Bookworm runtime package(s) (${toInstall.size} to install)")

        for ((idx, meta) in toInstall.withIndex()) {
            onProgress("Installing runtime libs (${idx + 1}/${toInstall.size}): ${meta.packageName}")
            val debFile = File(dlCache, "${meta.packageName}.deb")
            downloadFile(DEBIAN_MIRROR_BASE + meta.filename, debFile)
            if (meta.sha256.isNotEmpty()) {
                val got = sha256File(debFile)
                if (!got.equals(meta.sha256, ignoreCase = true)) {
                    debFile.delete()
                    error("SHA-256 mismatch for ${meta.packageName}: $got")
                }
            }
            extractDebArchive(debFile, rootfs)
            debFile.delete()
            File(markerDir, meta.packageName).writeText(meta.version, Charsets.UTF_8)
        }
    }

    private fun installBox64Package(dlCache: File, rootfs: File, onLog: (String) -> Unit) {
        val pkgText = downloadText(BOX64_PACKAGES_URL)
        val entries = parseDebianPackagesText(pkgText)
        val chosen = entries.filter { it.packageName == "box64-android" }.maxByOrNull { it.version }
            ?: entries.filter { it.packageName == "box64" }.maxByOrNull { it.version }
            ?: error("box64-android / box64 not found in ryanfortner/box64-debs")

        onLog("Downloading ${chosen.packageName} (${chosen.version})")
        val debFile = File(dlCache, "box64.deb")
        val relPath = chosen.filename.removePrefix("./")
        downloadFile(BOX64_REPO_BASE + relPath, debFile)
        if (chosen.sha256.isNotEmpty()) {
            val got = sha256File(debFile)
            if (!got.equals(chosen.sha256, ignoreCase = true)) {
                debFile.delete()
                error("Box64 SHA-256 mismatch: $got != ${chosen.sha256}")
            }
        }
        extractDebArchive(debFile, rootfs)
        debFile.delete()
        val box64Bin = resolveBox64Binary(rootfs)
            ?: error("box64 binary not found inside ${rootfs.absolutePath} after extracting ${chosen.packageName}")
        chmodPath(box64Bin, 0b111_101_101)
    }

    private fun initializeWinePrefix(
        context: Context,
        settings: AppSettings,
        onLog: (String) -> Unit,
    ): Boolean {
        val rootfs = File(settings.effectiveRootfsPath(context))
        val prefixHost = File(rootfs, settings.winePrefix.trimStart('/'))
        ensureDosDevicesLinks(prefixHost)
        if (!isWinePrefixReady(prefixHost)) {
            listOf("system.reg", "user.reg", "userdef.reg").forEach { name ->
                File(prefixHost, name).takeIf { it.isFile }?.delete()
            }
            onLog("Running wineboot -i inside non-root Direct Glibc runtime...")
            val rc = DirectGlibcRuntime.runBox64WineCommand(
                context = context,
                settings = settings,
                wineArgs = listOf("wineboot", "-i"),
                extraOverrides = "mscoree,mshtml=;winemenubuilder.exe=d",
                timeoutMs = 90_000L,
                onLog = onLog,
            )
            onLog("wineboot -i exited with code $rc")
        }

        val regCommands = listOf(
            listOf("reg", "add", "HKLM\\System\\CurrentControlSet\\Services\\winebus", "/v", "DisableUdevd", "/t", "REG_DWORD", "/d", "1", "/f"),
            listOf("reg", "add", "HKLM\\System\\CurrentControlSet\\Services\\winebus", "/v", "DisableHidraw", "/t", "REG_DWORD", "/d", "0", "/f"),
            listOf("reg", "add", "HKCU\\Software\\Wine", "/v", "Version", "/t", "REG_SZ", "/d", "win10", "/f"),
        )
        var allOk = true
        for (args in regCommands) {
            val rc = DirectGlibcRuntime.runBox64WineCommand(
                context = context,
                settings = settings,
                wineArgs = args,
                extraOverrides = "winemenubuilder.exe=d",
                timeoutMs = 30_000L,
                onLog = onLog,
            )
            if (rc != 0 && rc != 137) allOk = false
        }
        DirectGlibcRuntime.waitWineserver(context, settings, onLog, timeoutMs = 15_000L)
        DirectGlibcRuntime.killWineserver(context, settings)
        return allOk && isWinePrefixReady(prefixHost)
    }

    private data class DebPackageMeta(
        val packageName: String,
        val version: String,
        val filename: String,
        val sha256: String,
        val depends: List<String>,
    )

    private fun parseDebianPackagesText(text: String): List<DebPackageMeta> =
        parseDebianPackagesIndexStream(text.byteInputStream())

    private fun parseDebianPackagesIndex(stream: InputStream): Map<String, DebPackageMeta> {
        val map = linkedMapOf<String, DebPackageMeta>()
        for (meta in parseDebianPackagesIndexStream(stream)) {
            val prev = map[meta.packageName]
            if (prev == null || meta.version > prev.version) {
                map[meta.packageName] = meta
            }
        }
        return map
    }

    private fun parseDebianPackagesIndexStream(stream: InputStream): List<DebPackageMeta> {
        val result = mutableListOf<DebPackageMeta>()
        var pkg = ""
        var ver = ""
        var file = ""
        var sha = ""
        var deps = emptyList<String>()

        BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { reader ->
            while (true) {
                val line = reader.readLine()
                if (line.isNullOrEmpty()) {
                    if (pkg.isNotEmpty() && file.isNotEmpty()) {
                        result += DebPackageMeta(pkg, ver, file, sha, deps)
                    }
                    pkg = ""; ver = ""; file = ""; sha = ""; deps = emptyList()
                    if (line == null) break
                    continue
                }
                when {
                    line.startsWith("Package:") -> pkg = line.substringAfter(':').trim()
                    line.startsWith("Version:") -> ver = line.substringAfter(':').trim()
                    line.startsWith("Filename:") -> file = line.substringAfter(':').trim()
                    line.startsWith("SHA256:") -> sha = line.substringAfter(':').trim()
                    line.startsWith("Depends:") || line.startsWith("Pre-Depends:") -> {
                        val raw = line.substringAfter(':')
                        val parsed = raw.split(',').mapNotNull { token ->
                            val firstAlt = token.substringBefore('|').trim()
                            val clean = firstAlt.substringBefore('(').substringBefore(':').trim()
                            clean.ifEmpty { null }
                        }
                        deps = deps + parsed
                    }
                }
            }
        }
        return result
    }

    internal fun extractDebArchive(debFile: File, destRootfs: File) {
        var extractedData = false
        ArArchiveInputStream(BufferedInputStream(FileInputStream(debFile))).use { ar ->
            while (true) {
                val entry = ar.nextEntry ?: break
                if (!entry.name.startsWith("data.tar")) continue
                val wrapped = wrapTarDecompressor(entry.name, ar)
                    ?: error("Unsupported .deb data archive compression: ${entry.name} in ${debFile.name}")
                TarArchiveInputStream(wrapped).use { tar ->
                    extractTarStream(tar, destRootfs, stripComponents = 0, forceExecDirs = true)
                }
                extractedData = true
                break
            }
        }
        if (!extractedData) {
            error("No data.tar.* entry found in ${debFile.name}")
        }
    }

    fun extractTarArchive(
        archiveFile: File,
        destRoot: File,
        stripComponents: Int,
        forceExecDirs: Boolean,
    ) {
        BufferedInputStream(FileInputStream(archiveFile)).use { fis ->
            val decompressed = wrapTarDecompressor(archiveFile.name.lowercase(Locale.US), fis) ?: fis
            TarArchiveInputStream(decompressed).use { tar ->
                extractTarStream(tar, destRoot, stripComponents, forceExecDirs)
            }
        }
    }

    private fun wrapTarDecompressor(name: String, input: InputStream): InputStream? = when {
        name.endsWith(".xz") || name.endsWith(".txz") -> XZCompressorInputStream(input)
        name.endsWith(".zst") || name.endsWith(".tzst") -> ZstdCompressorInputStream(input)
        name.endsWith(".gz") || name.endsWith(".tgz") -> GzipCompressorInputStream(input)
        name.endsWith(".bz2") -> BZip2CompressorInputStream(input)
        name.endsWith(".tar") -> input
        else -> null
    }

    private fun extractTarStream(
        tar: TarArchiveInputStream,
        destRoot: File,
        stripComponents: Int,
        forceExecDirs: Boolean,
    ) {
        val deferredLinks = mutableListOf<Pair<File, String>>()
        val buf = ByteArray(16 * 1024)
        while (true) {
            val entry = tar.nextEntry ?: break
            var rawName = entry.name.trimStart('.', '/')
            if (stripComponents > 0) {
                val parts = rawName.split('/').filter { it.isNotEmpty() }
                if (parts.size <= stripComponents) continue
                rawName = parts.drop(stripComponents).joinToString("/")
            }
            if (rawName.isEmpty() || rawName.contains("..")) continue
            val outFile = File(destRoot, rawName)

            when {
                entry.isDirectory -> {
                    outFile.mkdirs()
                }
                entry.isSymbolicLink -> {
                    outFile.parentFile?.mkdirs()
                    deleteIfExistsIncludingBrokenSymlink(outFile)
                    val target = if (entry.linkName.startsWith("/")) {
                        destRoot.absolutePath + entry.linkName
                    } else {
                        entry.linkName
                    }
                    runCatching { Os.symlink(target, outFile.absolutePath) }
                }
                entry.isLink -> {
                    var targetName = entry.linkName.trimStart('.', '/')
                    if (stripComponents > 0) {
                        val parts = targetName.split('/').filter { it.isNotEmpty() }
                        targetName = if (parts.size > stripComponents) {
                            parts.drop(stripComponents).joinToString("/")
                        } else {
                            ""
                        }
                    }
                    if (targetName.isNotEmpty()) {
                        deferredLinks += outFile to targetName
                    }
                }
                entry.isFile -> {
                    outFile.parentFile?.mkdirs()
                    deleteIfExistsIncludingBrokenSymlink(outFile)
                    FileOutputStream(outFile).use { fos ->
                        while (true) {
                            val n = tar.read(buf)
                            if (n <= 0) break
                            fos.write(buf, 0, n)
                        }
                    }
                    val exec = (entry.mode and 0b001_001_001) != 0 ||
                        (forceExecDirs && isLikelyExecutablePath(rawName))
                    chmodPath(outFile, if (exec) 0b111_101_101 else 0b110_100_100)
                }
            }
        }
        for ((outFile, targetName) in deferredLinks) {
            val targetFile = File(destRoot, targetName)
            if (targetFile.exists()) {
                outFile.parentFile?.mkdirs()
                deleteIfExistsIncludingBrokenSymlink(outFile)
                runCatching { Os.link(targetFile.absolutePath, outFile.absolutePath) }
            }
        }
    }

    private fun isLikelyExecutablePath(relPath: String): Boolean {
        val lower = relPath.lowercase(Locale.US)
        return lower.startsWith("bin/") ||
            lower.startsWith("usr/bin/") ||
            lower.startsWith("usr/local/bin/") ||
            lower.contains(".so")
    }

    private fun deleteIfExistsIncludingBrokenSymlink(f: File) {
        if (f.exists() || runCatching { Os.lstat(f.absolutePath) }.isSuccess) {
            f.delete()
        }
    }

    private fun chmodPath(file: File, mode: Int) {
        runCatching { Os.chmod(file.absolutePath, mode) }
    }

    internal fun downloadFile(urlStr: String, dst: File) {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = true
            connectTimeout = 20_000
            readTimeout = 60_000
        }
        conn.inputStream.use { input ->
            FileOutputStream(dst).use { output -> input.copyTo(output) }
        }
    }

    internal fun downloadText(urlStr: String): String {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = true
            connectTimeout = 20_000
            readTimeout = 30_000
        }
        return conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
    }

    internal fun sha256File(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(16 * 1024)
        FileInputStream(file).use { fis ->
            while (true) {
                val n = fis.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    internal fun hasVcdsExe(dir: File): Boolean =
        findCaseInsensitive(dir, "VCDS.exe") != null || findCaseInsensitive(dir, "VCDS.exeL") != null

    fun findCaseInsensitive(dir: File, targetName: String): File? {
        if (!dir.isDirectory) return null
        val want = targetName.lowercase(Locale.US)
        return dir.listFiles()?.firstOrNull { it.isFile && it.name.lowercase(Locale.US) == want }
    }
}
