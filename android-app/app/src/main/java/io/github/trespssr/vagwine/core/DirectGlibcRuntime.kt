package io.github.trespssr.vagwine.core

import android.content.Context
import android.system.Os
import io.github.trespssr.vagwine.model.AppSettings
import io.github.trespssr.vagwine.model.ExecutionBackend
import io.github.trespssr.vagwine.model.LaunchMode
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.util.Locale
import java.util.concurrent.TimeUnit

data class DirectLaunchOutcome(
    val exitCode: Int,
    val appliedNoDynarec: String?,
)

object DirectGlibcRuntime {
    private fun glibcLibraryPath(rootfs: File): String = listOf(
        File(rootfs, "lib/aarch64-linux-gnu").absolutePath,
        File(rootfs, "usr/lib/aarch64-linux-gnu").absolutePath,
        File(rootfs, "lib").absolutePath,
        File(rootfs, "usr/lib").absolutePath,
        File(rootfs, "usr/local/lib").absolutePath,
    ).joinToString(":")

    private fun ensureDirectFontsConf(rootfs: File): File {
        val tmpDir = File(rootfs, "tmp").apply { mkdirs() }
        val cacheDir = File(tmpDir, "fontconfig-cache").apply { mkdirs() }
        val fontsDir = File(rootfs, "usr/share/fonts").absolutePath
        val localFontsDir = File(rootfs, "usr/local/share/fonts").absolutePath
        val confFile = File(tmpDir, "vcds-fonts.conf")
        val xml = """
            <?xml version="1.0"?>
            <!DOCTYPE fontconfig SYSTEM "urn:fontconfig:fonts.dtd">
            <fontconfig>
              <dir>$fontsDir</dir>
              <dir>$localFontsDir</dir>
              <cachedir>${cacheDir.absolutePath}</cachedir>
            </fontconfig>
        """.trimIndent() + "\n"
        if (!confFile.isFile || confFile.readText(Charsets.UTF_8) != xml) {
            confFile.writeText(xml, Charsets.UTF_8)
        }
        return confFile
    }

    private fun box64LibraryPath(rootfs: File): String = listOf(
        File(rootfs, "usr/lib/box64-x86_64-linux-gnu").absolutePath,
        File(rootfs, "usr/lib/box64-i386-linux-gnu").absolutePath,
        File(rootfs, "lib/x86_64-linux-gnu").absolutePath,
        File(rootfs, "usr/lib/x86_64-linux-gnu").absolutePath,
    ).joinToString(":")

    fun buildGlibcCommand(
        context: Context,
        settings: AppSettings,
        targetBinary: File,
        args: List<String>,
    ): List<String> {
        val rootfs = File(settings.effectiveRootfsPath(context))
        val ldLinux = NonRootRuntimeBootstrapper.resolveLdLinux(rootfs)
            ?: error("Missing ld-linux-aarch64.so.1 inside ${rootfs.absolutePath}")
        val libPath = glibcLibraryPath(rootfs)

        if (settings.executionBackend == ExecutionBackend.PROOT_FALLBACK) {
            val prootBin = listOf(
                File(context.applicationInfo.nativeLibraryDir, "libproot.so"),
                File(context.filesDir, "bin/proot"),
                File(rootfs, "usr/bin/proot"),
            ).firstOrNull { it.isFile && it.canExecute() }
            if (prootBin != null) {
                return listOf(
                    prootBin.absolutePath,
                    "-S",
                    rootfs.absolutePath,
                    "-w",
                    "/root",
                    targetBinary.absolutePath,
                ) + args
            }
        }

        val arm64CompatSo = File(rootfs, "opt/vagwine-shims/aarch64/libvagwine_arm64_compat.so")
        val preloadArgs = if (arm64CompatSo.isFile) {
            listOf("--preload", arm64CompatSo.absolutePath)
        } else {
            emptyList()
        }

        return listOf(
            ldLinux.absolutePath,
            "--library-path",
            libPath,
        ) + preloadArgs + listOf(targetBinary.absolutePath) + args
    }

    fun applyEnvironment(
        env: MutableMap<String, String>,
        context: Context,
        settings: AppSettings,
        displayNumber: Int = 0,
        x11SocketDir: String = "",
        hidSocketPath: String? = null,
        ftdiBrokerPort: Int? = null,
        noDynarecRange: String? = null,
        extraOverrides: String? = null,
        posixLocale: String = "C.UTF-8",
    ) {
        val rootfs = File(settings.effectiveRootfsPath(context))
        val tmpDir = File(rootfs, "tmp").apply { mkdirs() }
        File(tmpDir, "shm").mkdirs()

        val shimsBase = File(rootfs, "opt/vagwine-shims")
        val hostsBlockSo = File(shimsBase, "x86_64/libvagwine_net_filter.so")
        val hidrawShimSo = File(shimsBase, "x86_64/libandroid_hidraw_shim.so")
        val arm64CompatSo = File(shimsBase, "aarch64/libvagwine_arm64_compat.so")

        val x64Preloads = listOf(hostsBlockSo, hidrawShimSo)
            .filter { it.isFile }
            .joinToString(":") { it.absolutePath }

        val wineDirHost = File(rootfs, settings.wineDir.trimStart('/')).absolutePath
        val prefixHost = File(rootfs, settings.winePrefix.trimStart('/')).apply { mkdirs() }.absolutePath
        val homeHost = File(rootfs, "root").apply { mkdirs() }.absolutePath

        env["HOME"] = homeHost
        env["TERM"] = "xterm-256color"
        env["TMPDIR"] = tmpDir.absolutePath
        env["PATH"] = "$wineDirHost/bin:${File(rootfs, "usr/local/bin").absolutePath}:${File(rootfs, "usr/bin").absolutePath}:/system/bin"
        env["WINEPREFIX"] = prefixHost
        env["WINEARCH"] = "win64"
        env["WINEDLLOVERRIDES"] = extraOverrides ?: "winemenubuilder.exe=d"
        env["WINEDEBUG"] = settings.diagnosticPreset.wineDebug
        if (x11SocketDir.isNotBlank()) {
            env["DISPLAY"] = ":$displayNumber"
            env["VAGWINE_X11_DIR"] = x11SocketDir
        } else {
            env.remove("DISPLAY")
            env.remove("VAGWINE_X11_DIR")
        }
        env["VK_ICD_FILENAMES"] = "/dev/null"
        env["VK_DRIVER_FILES"] = "/dev/null"
        env["LIBGL_ALWAYS_SOFTWARE"] = "1"

        env["VAGWINE_ROOTFS"] = rootfs.absolutePath
        env["VAGWINE_TMPDIR"] = tmpDir.absolutePath
        env["VAGWINE_ALLOW_NET"] = if (settings.allowNet) "1" else "0"
        if (!hidSocketPath.isNullOrBlank()) env["VAGWINE_HID_SOCK"] = hidSocketPath else env.remove("VAGWINE_HID_SOCK")
        if (ftdiBrokerPort != null && ftdiBrokerPort > 0) {
            env["VAGWINE_FTDI_PORT"] = ftdiBrokerPort.toString()
            env["VAGWINE_FTDI_DEBUG"] = if (settings.diagnosticPreset == io.github.trespssr.vagwine.model.DiagnosticPreset.USB_HID_SERIAL) "1" else "0"
        } else {
            env.remove("VAGWINE_FTDI_PORT")
            env.remove("VAGWINE_FTDI_DEBUG")
        }

        env.remove("LD_PRELOAD")
        env["VAGWINE_LD_LINUX"] = NonRootRuntimeBootstrapper.resolveLdLinux(rootfs)?.absolutePath.orEmpty()
        env["VAGWINE_GLIBC_LIBPATH"] = glibcLibraryPath(rootfs)
        env["GLIBC_TUNABLES"] = "glibc.pthread.rseq=0"
        if (arm64CompatSo.isFile) {
            env["VAGWINE_ARM64_PRELOAD"] = arm64CompatSo.absolutePath
        } else {
            env.remove("VAGWINE_ARM64_PRELOAD")
        }
        env["VAGWINE_BOX64_BIN"] = NonRootRuntimeBootstrapper.resolveBox64Binary(rootfs)?.absolutePath.orEmpty()
        env["BOX64_LD_LIBRARY_PATH"] = box64LibraryPath(rootfs)
        env["FONTCONFIG_FILE"] = ensureDirectFontsConf(rootfs).absolutePath
        env.remove("FONTCONFIG_PATH")
        env["XLOCALEDIR"] = File(rootfs, "usr/share/X11/locale").absolutePath
        env["XKEYSYMDB"] = File(rootfs, "usr/share/X11/XKeysymDB").absolutePath
        env["SSL_CERT_FILE"] = File(rootfs, "etc/ssl/certs/ca-certificates.crt").absolutePath
        env["LOCPATH"] = File(rootfs, "usr/lib/locale").absolutePath
        env["LANG"] = posixLocale
        env["LC_ALL"] = posixLocale
        env["LC_CTYPE"] = posixLocale
        val gconvDir = File(rootfs, "usr/lib/aarch64-linux-gnu/gconv")
        if (gconvDir.isDirectory) {
            env["GCONV_PATH"] = gconvDir.absolutePath
        } else {
            env.remove("GCONV_PATH")
        }

        if (x64Preloads.isNotEmpty()) env["BOX64_LD_PRELOAD"] = x64Preloads

        env["BOX64_NOBANNER"] = "1"
        env["BOX64_LOG"] = settings.diagnosticPreset.box64Log
        env["BOX64_DYNAREC_SAFEFLAGS"] = if (settings.safeDynarec) "2" else "1"
        env["BOX64_DYNAREC_STRONGMEM"] = if (settings.safeDynarec) "2" else "1"
        env["BOX64_DYNAREC_BIGBLOCK"] = "0"
        env["BOX64_DYNAREC_CALLRET"] = "0"
        if (settings.safeDynarec) {
            env["BOX64_DYNAREC_WEAKBARRIER"] = "0"
        }
        if (settings.interpreter) {
            env["BOX64_DYNAREC"] = "0"
        } else if (!noDynarecRange.isNullOrBlank()) {
            env["BOX64_NODYNAREC"] = noDynarecRange
        }
    }

    fun runBox64Command(
        context: Context,
        settings: AppSettings,
        box64Args: List<String>,
        workingDir: File? = null,
        displayNumber: Int = 0,
        x11SocketDir: String = "",
        hidSocketPath: String? = null,
        ftdiBrokerPort: Int? = null,
        noDynarecRange: String? = null,
        extraOverrides: String? = null,
        posixLocale: String = "C.UTF-8",
        timeoutMs: Long = 0L,
        onProcessStarted: ((Process) -> Unit)? = null,
        onLog: (String) -> Unit,
    ): Int {
        val rootfs = File(settings.effectiveRootfsPath(context))
        NonRootRuntimeBootstrapper.extractShims(context, rootfs)
        GlibcSeccompPatcher.ensureRootfsPatched(rootfs, onLog)
        NonRootRuntimeBootstrapper.ensureHostsAndResolvConf(rootfs, settings.allowNet)

        val box64Bin = NonRootRuntimeBootstrapper.resolveBox64Binary(rootfs) ?: run {
            onLog("[vcds] ERROR: box64 not found inside ${rootfs.absolutePath}")
            return 127
        }
        val cmd = buildGlibcCommand(context, settings, box64Bin, box64Args)
        val pb = ProcessBuilder(cmd)
            .redirectErrorStream(true)
        if (workingDir != null && workingDir.isDirectory) {
            pb.directory(workingDir)
        }
        applyEnvironment(
            env = pb.environment(),
            context = context,
            settings = settings,
            displayNumber = displayNumber,
            x11SocketDir = x11SocketDir,
            hidSocketPath = hidSocketPath,
            ftdiBrokerPort = ftdiBrokerPort,
            noDynarecRange = noDynarecRange,
            extraOverrides = extraOverrides,
            posixLocale = posixLocale,
        )

        return executeProcess(pb, timeoutMs, onProcessStarted, onLog)
    }

    fun runNativeGlibcCommand(
        context: Context,
        settings: AppSettings,
        targetBinary: File,
        nativeArgs: List<String>,
        workingDir: File? = null,
        timeoutMs: Long = 120_000L,
        onLog: (String) -> Unit,
    ): Int {
        val rootfs = File(settings.effectiveRootfsPath(context))
        NonRootRuntimeBootstrapper.extractShims(context, rootfs)
        GlibcSeccompPatcher.ensureRootfsPatched(rootfs, onLog)

        if (!targetBinary.isFile) {
            onLog("[vcds] ERROR: Native binary not found: ${targetBinary.absolutePath}")
            return 127
        }
        val cmd = buildGlibcCommand(context, settings, targetBinary, nativeArgs)
        val pb = ProcessBuilder(cmd)
            .redirectErrorStream(true)
        if (workingDir != null && workingDir.isDirectory) {
            pb.directory(workingDir)
        }
        applyEnvironment(
            env = pb.environment(),
            context = context,
            settings = settings,
        )
        pb.environment()["VAGWINE_BOX64_BIN"] = targetBinary.absolutePath
        pb.environment().remove("BOX64_LD_PRELOAD")

        return executeProcess(pb, timeoutMs, null, onLog)
    }

    private fun executeProcess(
        pb: ProcessBuilder,
        timeoutMs: Long,
        onProcessStarted: ((Process) -> Unit)?,
        onLog: (String) -> Unit,
    ): Int {
        val proc = pb.start()
        onProcessStarted?.invoke(proc)
        val readerThread = Thread(
            {
                runCatching {
                    BufferedReader(InputStreamReader(proc.inputStream)).use { reader ->
                        while (true) {
                            val line = reader.readLine() ?: break
                            onLog(line)
                        }
                    }
                }
            },
            "vcds-proc-log",
        ).apply {
            isDaemon = true
            start()
        }

        val exitCode = if (timeoutMs > 0L) {
            val finished = proc.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            if (!finished) {
                onLog("[vcds] Command timed out after ${timeoutMs / 1000}s; terminating process")
                proc.destroyForcibly()
                proc.waitFor(2, TimeUnit.SECONDS)
                124
            } else {
                proc.exitValue()
            }
        } else {
            proc.waitFor()
        }

        // Allow trailing output from the direct child to flush, then close pipes so
        // inherited Wine background daemons do not keep the reader blocked.
        readerThread.join(300)
        runCatching { proc.inputStream.close() }
        runCatching { proc.errorStream.close() }
        runCatching { proc.outputStream.close() }
        readerThread.join(200)
        return exitCode
    }

    fun runBox64WineCommand(
        context: Context,
        settings: AppSettings,
        wineArgs: List<String>,
        workingDir: File? = null,
        displayNumber: Int = 0,
        x11SocketDir: String = "",
        hidSocketPath: String? = null,
        ftdiBrokerPort: Int? = null,
        noDynarecRange: String? = null,
        extraOverrides: String? = null,
        posixLocale: String = "C.UTF-8",
        timeoutMs: Long = 0L,
        onProcessStarted: ((Process) -> Unit)? = null,
        onLog: (String) -> Unit,
    ): Int {
        val rootfs = File(settings.effectiveRootfsPath(context))
        val wineBin = File(rootfs, "${settings.wineDir.trimStart('/')}/bin/wine")
        return runBox64Command(
            context = context,
            settings = settings,
            box64Args = listOf(wineBin.absolutePath) + wineArgs,
            workingDir = workingDir,
            displayNumber = displayNumber,
            x11SocketDir = x11SocketDir,
            hidSocketPath = hidSocketPath,
            ftdiBrokerPort = ftdiBrokerPort,
            noDynarecRange = noDynarecRange,
            extraOverrides = extraOverrides,
            posixLocale = posixLocale,
            timeoutMs = timeoutMs,
            onProcessStarted = onProcessStarted,
            onLog = onLog,
        )
    }

    fun waitWineserver(
        context: Context,
        settings: AppSettings,
        onLog: (String) -> Unit,
        timeoutMs: Long = 0L,
    ) {
        val rootfs = File(settings.effectiveRootfsPath(context))
        val wineserver = File(rootfs, "${settings.wineDir.trimStart('/')}/bin/wineserver")
        if (!wineserver.isFile) return
        runBox64Command(
            context = context,
            settings = settings,
            box64Args = listOf(wineserver.absolutePath, "-w"),
            timeoutMs = timeoutMs,
            onLog = onLog,
        )
    }

    fun killWineserver(context: Context, settings: AppSettings) {
        val rootfs = File(settings.effectiveRootfsPath(context))
        val wineserver = File(rootfs, "${settings.wineDir.trimStart('/')}/bin/wineserver")
        if (wineserver.isFile) {
            runCatching {
                runBox64Command(
                    context = context,
                    settings = settings,
                    box64Args = listOf(wineserver.absolutePath, "-k"),
                    timeoutMs = 10_000L,
                    onLog = {},
                )
            }
        }
        killOrphanedWineProcesses(context, settings)
    }

    fun killOrphanedWineProcesses(context: Context, settings: AppSettings): Int {
        val rootfsPath = File(settings.effectiveRootfsPath(context)).absolutePath
        val myPid = android.os.Process.myPid()
        val procDirs = File("/proc").listFiles() ?: return 0
        var killed = 0
        for (entry in procDirs) {
            val pid = entry.name.toIntOrNull() ?: continue
            if (pid == myPid) continue
            val cmdline = runCatching {
                File(entry, "cmdline").readBytes()
                    .toString(Charsets.UTF_8)
                    .replace('\u0000', ' ')
            }.getOrNull() ?: continue
            if (cmdline.contains(rootfsPath)) {
                runCatching {
                    android.os.Process.killProcess(pid)
                    killed++
                }
            }
        }
        return killed
    }

    fun resolveNoDynarecForDir(vcdsDir: File): String? {
        val vcdsBin = NonRootRuntimeBootstrapper.findCaseInsensitive(vcdsDir, "VCDS.exe")
            ?: NonRootRuntimeBootstrapper.findCaseInsensitive(vcdsDir, "VCDS.exeL")
            ?: return null
        return PeHeaderParser.parseEntryPage(vcdsBin)?.box64NoDynarecArg
    }

    fun launchApp(
        context: Context,
        settings: AppSettings,
        effectiveMode: LaunchMode,
        displayNumber: Int,
        x11SocketDir: String,
        hidSocketPath: String?,
        ftdiBrokerPort: Int? = null,
        installerExeHostPath: String?,
        onProcessStarted: (Process) -> Unit,
        onLog: (String) -> Unit,
    ): DirectLaunchOutcome {
        val rootfs = File(settings.effectiveRootfsPath(context))
        val summary = NonRootRuntimeBootstrapper.inspectNonRootInstall(context, settings)
        val appDir = if (summary.appDir.isNotEmpty()) {
            File(rootfs, summary.appDir.trimStart('/'))
        } else {
            File(rootfs, "${settings.winePrefix.trimStart('/')}/drive_c/Ross-Tech/VCDS")
        }

        var tempLink: File? = null
        var appliedRange: String? = null
        val swappedDllBackups = mutableListOf<Pair<File, File>>()
        try {
            val targetExe: File = if (!installerExeHostPath.isNullOrBlank() && File(installerExeHostPath).isFile) {
                File(installerExeHostPath)
            } else {
                val chosen = when (effectiveMode) {
                    LaunchMode.HID_HELPER -> {
                        val prefixRoot = File(rootfs, settings.winePrefix.trimStart('/'))
                        listOf(
                            File(prefixRoot, "drive_c/Program Files (x86)/VIIPlusLoader"),
                            File(prefixRoot, "drive_c/Program Files/VIIPlusLoader"),
                            File(prefixRoot, "drive_c/VIIPlusLoader"),
                            appDir,
                        ).firstNotNullOfOrNull {
                            NonRootRuntimeBootstrapper.findCaseInsensitive(it, "VIIPlusLoader.exe")
                        } ?: NonRootRuntimeBootstrapper.findCaseInsensitive(appDir, "VCDSLoader.exe")
                    }
                    LaunchMode.SERIAL_HELPER -> {
                        NonRootRuntimeBootstrapper.findCaseInsensitive(appDir, "VCDSLoader.exe")
                    }
                    else -> null
                } ?: NonRootRuntimeBootstrapper.findCaseInsensitive(appDir, "VCDS.exe")
                    ?: NonRootRuntimeBootstrapper.findCaseInsensitive(appDir, "VCDS.exeL")
                    ?: run {
                        onLog("[vagwine] ERROR: No target executable or helper found inside ${appDir.absolutePath}")
                        return DirectLaunchOutcome(1, null)
                    }

                if (chosen.name.equals("VCDS.exeL", ignoreCase = true)) {
                    val plainExe = File(chosen.parentFile, "VCDS.exe")
                    if (!plainExe.exists()) {
                        Os.link(chosen.absolutePath, plainExe.absolutePath)
                        tempLink = plainExe
                    }
                    plainExe
                } else {
                    chosen
                }
            }

            val lower = targetExe.name.lowercase(Locale.US)
            if (lower == "vcdsloader.exe" || lower == "viiplusloader.exe") {
                val targetDir = targetExe.parentFile ?: appDir
                val primaryBin = NonRootRuntimeBootstrapper.findCaseInsensitive(targetDir, "VCDS.exe")
                    ?: NonRootRuntimeBootstrapper.findCaseInsensitive(targetDir, "VCDS.exeL")
                val parsedBin = primaryBin?.let { PeHeaderParser.parseEntryPage(it) }
                if (parsedBin?.is64Bit == true) {
                    onLog("[vagwine] WARNING: ${primaryBin.name} is 64-bit, which is incompatible with ${targetExe.name}. Reinstall using the 32-bit option on the Home screen.")
                }
                if (!settings.interpreter) {
                    appliedRange = parsedBin?.box64NoDynarecArg
                    if (appliedRange != null) {
                        onLog("[pe] Computed BOX64_NODYNAREC=$appliedRange")
                    }
                }
            }

            val wineArgs = if (settings.geometryPreset.isNotBlank()) {
                listOf("explorer", "/desktop=VagWine,${settings.geometryPreset}", targetExe.name)
            } else {
                listOf(targetExe.name)
            }

            NonRootRuntimeBootstrapper.extractShims(context, rootfs)
            val dllDir = targetExe.parentFile ?: appDir
            val prefixHost = File(rootfs, settings.winePrefix.trimStart('/'))
            val resolvedLocale = WineLocaleManager.resolveEffectiveLocale(
                mode = settings.localeMode,
                appDir = dllDir,
                targetExe = targetExe,
            )
            if (resolvedLocale.useCyrillic && !WineLocaleManager.hasRussianLocaleData(rootfs)) {
                onLog("[locale] WARNING: ru_RU.utf8 missing in ${rootfs.absolutePath}/usr/lib/locale; applying Wine CP1251 registry only")
            }
            WineLocaleManager.syncWinePrefixLocale(
                prefixDir = prefixHost,
                resolved = resolvedLocale,
                onBeforeWrite = { killWineserver(context, settings) },
                onLog = onLog,
            )

            if (ftdiBrokerPort != null && ftdiBrokerPort > 0 && dllDir.isDirectory) {
                stageFtdiDllOverride(dllDir, File(rootfs, "opt/vagwine-shims/win32/rt-usb.dll"), "RT-USB.dll", swappedDllBackups, onLog)
                stageFtdiDllOverride(dllDir, File(rootfs, "opt/vagwine-shims/win64/rtus64.dll"), "RTUS64.dll", swappedDllBackups, onLog)
            }

            onLog("[vagwine] Launching ${targetExe.absolutePath} (${resolvedLocale.posixLocale}, ${resolvedLocale.reason}, DISPLAY=:$displayNumber)")
            var rc = runBox64WineCommand(
                context = context,
                settings = settings,
                wineArgs = wineArgs,
                workingDir = targetExe.parentFile,
                displayNumber = displayNumber,
                x11SocketDir = x11SocketDir,
                hidSocketPath = hidSocketPath,
                ftdiBrokerPort = ftdiBrokerPort,
                noDynarecRange = appliedRange,
                posixLocale = resolvedLocale.posixLocale,
                onProcessStarted = onProcessStarted,
                onLog = onLog,
            )
            waitWineserver(context, settings, onLog)
            if (rc == 137) rc = 0
            return DirectLaunchOutcome(rc, appliedRange)
        } finally {
            for ((targetFile, backupFile) in swappedDllBackups.asReversed()) {
                runCatching {
                    if (backupFile.isFile) {
                        backupFile.copyTo(targetFile, overwrite = true)
                        backupFile.delete()
                    } else {
                        targetFile.delete()
                    }
                }
            }
            tempLink?.let { runCatching { it.delete() } }
        }
    }

    private fun stageFtdiDllOverride(
        targetDir: File,
        shimDll: File,
        dllName: String,
        backups: MutableList<Pair<File, File>>,
        onLog: (String) -> Unit,
    ) {
        if (!shimDll.isFile) {
            onLog("[usb] Missing FTDI shim asset at ${shimDll.absolutePath}")
            return
        }
        val existing = NonRootRuntimeBootstrapper.findCaseInsensitive(targetDir, dllName)
        val targetFile = existing ?: File(targetDir, dllName)
        val backupFile = File(targetDir, "${targetFile.name}.vagwine-orig")
        if (targetFile.isFile && !backupFile.exists()) {
            targetFile.copyTo(backupFile, overwrite = false)
        }
        shimDll.copyTo(targetFile, overwrite = true)
        Os.chmod(targetFile.absolutePath, 0b111_101_101)
        backups += targetFile to backupFile
        onLog("[usb] Active FTDI D2XX shim -> ${targetFile.name}")
    }
}
