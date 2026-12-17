package io.github.trespssr.vagwine.core

import android.content.Context
import android.system.Os
import io.github.trespssr.vagwine.model.AppInstallSummary
import io.github.trespssr.vagwine.model.AppSettings
import io.github.trespssr.vagwine.model.CpuTranslator
import io.github.trespssr.vagwine.model.DiagnosticPreset
import io.github.trespssr.vagwine.model.ExecutionBackend
import io.github.trespssr.vagwine.model.LaunchMode
import java.io.File
import java.util.Locale

object BionicArm64ecEngine : RuntimeEngine {
    override val backend: ExecutionBackend = ExecutionBackend.BIONIC_ARM64EC

    override fun isReady(context: Context, settings: AppSettings): Boolean =
        BionicRuntimeBootstrapper.isRuntimeReady(context, settings)

    override fun winePrefixDir(context: Context, settings: AppSettings): File =
        BionicRuntimeBootstrapper.winePrefixDir(context, settings)

    override fun appDir(context: Context, settings: AppSettings): File =
        BionicRuntimeBootstrapper.resolveVcdsDir(context, settings)

    override fun tmpDir(context: Context, settings: AppSettings): File =
        BionicRuntimeBootstrapper.tmpDir(context)

    override fun inspectInstall(context: Context, settings: AppSettings): AppInstallSummary =
        BionicRuntimeBootstrapper.inspectInstall(context, settings)

    override suspend fun bootstrapFromNetwork(
        context: Context,
        settings: AppSettings,
        onProgress: (String) -> Unit,
        onLog: (String) -> Unit,
    ): Boolean = BionicRuntimeBootstrapper.bootstrapFromNetwork(context, settings, onProgress, onLog)

    override suspend fun importArchive(
        context: Context,
        archiveFile: File,
        settings: AppSettings,
        onLog: (String) -> Unit,
    ): Boolean = BionicRuntimeBootstrapper.importArchive(context, archiveFile, settings, onLog)

    private fun ensureBionicFontsConf(wineDir: File, tmpDir: File): File {
        val cacheDir = File(tmpDir, "fontconfig-cache").apply { mkdirs() }
        val fontsDir = File(wineDir, "share/fonts").absolutePath
        val confFile = File(tmpDir, "vcds-fonts.conf")
        val xml = """
            <?xml version="1.0"?>
            <!DOCTYPE fontconfig SYSTEM "urn:fontconfig:fonts.dtd">
            <fontconfig>
              <dir>$fontsDir</dir>
              <dir>/system/fonts</dir>
              <cachedir>${cacheDir.absolutePath}</cachedir>
            </fontconfig>
        """.trimIndent() + "\n"
        if (!confFile.isFile || confFile.readText(Charsets.UTF_8) != xml) {
            confFile.writeText(xml, Charsets.UTF_8)
        }
        return confFile
    }

    private fun ensureX11SocketSymlink(tmpDir: File, x11SocketDir: String) {
        if (x11SocketDir.isBlank()) return
        val x11Link = File(tmpDir, ".X11-unix")
        if (x11Link.absolutePath == File(x11SocketDir).absolutePath) return
        val existingTarget = runCatching { Os.readlink(x11Link.absolutePath) }.getOrNull()
        if (existingTarget == x11SocketDir) return
        runCatching {
            if (x11Link.exists() || existingTarget != null) {
                if (x11Link.isDirectory && existingTarget == null) {
                    x11Link.deleteRecursively()
                } else {
                    x11Link.delete()
                }
            }
            Os.symlink(x11SocketDir, x11Link.absolutePath)
        }
    }

    fun buildEnvironmentMap(
        wineDir: File,
        prefixDir: File,
        tmpDir: File,
        settings: AppSettings,
        displayNumber: Int = 0,
        x11SocketDir: String = "",
        hidSocketPath: String? = null,
        ftdiBrokerPort: Int? = null,
        noDynarecRange: String? = null,
        extraOverrides: String? = null,
        posixLocale: String = "C.UTF-8",
        fontConfigFile: File = File(tmpDir, "vcds-fonts.conf"),
        wineDebugOverride: String? = null,
    ): Map<String, String> {
        val env = linkedMapOf<String, String>()
        val homeDir = File(prefixDir.parentFile ?: tmpDir, "wine-home")
        val wineUnixLib = File(wineDir, "lib/wine/aarch64-unix").absolutePath
        val runtimeLib = File(wineDir, "lib").absolutePath

        env["HOME"] = homeDir.absolutePath
        env["TERM"] = "xterm-256color"
        env["TMPDIR"] = tmpDir.absolutePath
        env["WINE_TMPDIR"] = tmpDir.absolutePath
        env["PATH"] = "${File(wineDir, "bin").absolutePath}:/system/bin"
        env["LD_LIBRARY_PATH"] = "$runtimeLib:$wineUnixLib"
        env["WINELOADER"] = File(wineDir, "bin/wine").absolutePath
        env["WINESERVER"] = File(wineDir, "bin/wineserver").absolutePath
        env["WINEDLLPATH"] = File(wineDir, "lib/wine").absolutePath
        env["XDG_DATA_DIRS"] = File(wineDir, "share").absolutePath
        env["WINEPREFIX"] = prefixDir.absolutePath
        env["WINEARCH"] = "win64"
        env["WINEDLLOVERRIDES"] = extraOverrides ?: "winemenubuilder.exe=d"
        env["WINEDEBUG"] = wineDebugOverride ?: settings.diagnosticPreset.wineDebug

        env["HODLL"] = settings.cpuTranslator.hoDll32
        env["HODLL64"] = settings.cpuTranslator.hoDll64

        env["VCDS_BLOCK_ROSSTECH"] = if (settings.allowNet) "0" else "1"
        env["VAGWINE_ALLOW_NET"] = if (settings.allowNet) "1" else "0"

        if (!hidSocketPath.isNullOrBlank()) {
            env["VCDS_HID_SOCK"] = hidSocketPath
            env["VAGWINE_HID_SOCK"] = hidSocketPath
        }
        if (ftdiBrokerPort != null && ftdiBrokerPort > 0) {
            env["VAGWINE_FTDI_PORT"] = ftdiBrokerPort.toString()
            env["VAGWINE_FTDI_DEBUG"] = if (settings.diagnosticPreset == DiagnosticPreset.USB_HID_SERIAL) "1" else "0"
        }

        if (x11SocketDir.isNotBlank()) {
            env["DISPLAY"] = "unix:${x11SocketDir.trimEnd('/')}/X$displayNumber"
            env["VAGWINE_X11_DIR"] = x11SocketDir
        }

        env["FONTCONFIG_FILE"] = fontConfigFile.absolutePath
        env["XLOCALEDIR"] = File(wineDir, "share/X11/locale").absolutePath
        env["XKEYSYMDB"] = File(wineDir, "share/X11/XKeysymDB").absolutePath
        env["VCDS_LOCALE"] = posixLocale
        env["VAGWINE_LOCALE"] = posixLocale
        env["LANG"] = posixLocale
        env["LC_ALL"] = posixLocale
        env["LC_CTYPE"] = posixLocale

        if (settings.cpuTranslator == CpuTranslator.WOWBOX64) {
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
        } else {
            val fexCache = File(prefixDir.parentFile ?: tmpDir, "fex-cache")
            env["XDG_CACHE_HOME"] = fexCache.absolutePath
            env["FEX_MULTIBLOCK"] = "1"
            env["FEX_TSOENABLED"] = "1"
            env["FEX_HALFBARRIERTSOENABLED"] = "1"
            env["FEX_ENABLECODECACHINGWIP"] = "1"
            if (settings.diagnosticPreset == DiagnosticPreset.LOADER_CRASH) {
                env["FEX_OUTPUTLOG"] = "stderr"
            }
        }

        return env
    }

    override fun runWineCommand(
        context: Context,
        settings: AppSettings,
        wineArgs: List<String>,
        workingDir: File?,
        displayNumber: Int,
        x11SocketDir: String,
        hidSocketPath: String?,
        ftdiBrokerPort: Int?,
        noDynarecRange: String?,
        extraOverrides: String?,
        posixLocale: String,
        timeoutMs: Long,
        onProcessStarted: ((Process) -> Unit)?,
        onLog: (String) -> Unit,
    ): Int = runWineCommandWithDebug(
        context = context,
        settings = settings,
        wineArgs = wineArgs,
        workingDir = workingDir,
        displayNumber = displayNumber,
        x11SocketDir = x11SocketDir,
        hidSocketPath = hidSocketPath,
        ftdiBrokerPort = ftdiBrokerPort,
        noDynarecRange = noDynarecRange,
        extraOverrides = extraOverrides,
        posixLocale = posixLocale,
        wineDebugOverride = null,
        timeoutMs = timeoutMs,
        onProcessStarted = onProcessStarted,
        onLog = onLog,
    )

    fun runWineCommandWithDebug(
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
        wineDebugOverride: String? = null,
        timeoutMs: Long = 0L,
        onProcessStarted: ((Process) -> Unit)? = null,
        onLog: (String) -> Unit,
    ): Int {
        val wineDir = BionicRuntimeBootstrapper.wineDir(context, settings)
        val prefixDir = BionicRuntimeBootstrapper.winePrefixDir(context, settings).apply { mkdirs() }
        val tmpDir = BionicRuntimeBootstrapper.tmpDir(context)
        val wineBin = BionicRuntimeBootstrapper.resolveWineBinary(wineDir)
        if (!wineBin.isFile) {
            onLog("[bionic] ERROR: wine binary not found inside ${wineDir.absolutePath}")
            return 127
        }

        val fontConf = ensureBionicFontsConf(wineDir, tmpDir)
        ensureX11SocketSymlink(tmpDir, x11SocketDir)
        val homeDir = File(prefixDir.parentFile ?: tmpDir, "wine-home").apply { mkdirs() }
        if (settings.cpuTranslator == CpuTranslator.FEXCORE) {
            File(prefixDir.parentFile ?: tmpDir, "fex-cache").mkdirs()
        }

        val pb = ProcessBuilder(listOf(wineBin.absolutePath) + wineArgs)
            .redirectErrorStream(true)
        if (workingDir != null && workingDir.isDirectory) {
            pb.directory(workingDir)
        }
        val env = pb.environment()
        env.remove("LD_PRELOAD")
        env.remove("FONTCONFIG_PATH")
        env.putAll(
            buildEnvironmentMap(
                wineDir = wineDir,
                prefixDir = prefixDir,
                tmpDir = tmpDir,
                settings = settings,
                displayNumber = displayNumber,
                x11SocketDir = x11SocketDir,
                hidSocketPath = hidSocketPath,
                ftdiBrokerPort = ftdiBrokerPort,
                noDynarecRange = noDynarecRange,
                extraOverrides = extraOverrides,
                posixLocale = posixLocale,
                fontConfigFile = fontConf,
                wineDebugOverride = wineDebugOverride,
            ),
        )
        return WineRuntimeUtils.executeProcess(pb, timeoutMs, onProcessStarted, onLog)
    }

    override fun launchTargetApp(
        context: Context,
        settings: AppSettings,
        effectiveMode: LaunchMode,
        displayNumber: Int,
        x11SocketDir: String,
        hidSocketPath: String?,
        ftdiBrokerPort: Int?,
        installerExeHostPath: String?,
        onProcessStarted: (Process) -> Unit,
        onLog: (String) -> Unit,
    ): DirectLaunchOutcome {
        val wineDir = BionicRuntimeBootstrapper.wineDir(context, settings)
        val prefixDir = BionicRuntimeBootstrapper.winePrefixDir(context, settings)
        if (!WineRuntimeUtils.isWinePrefixReady(prefixDir)) {
            onLog("[bionic] Wine prefix incomplete; initializing Wine 11.18 prefix before launch...")
            BionicRuntimeBootstrapper.ensureWinePrefixInitialized(context, settings, onLog)
        }
        val appDir = BionicRuntimeBootstrapper.resolveVcdsDir(context, settings)

        var tempLink: File? = null
        var appliedRange: String? = null
        val swappedDllBackups = mutableListOf<Pair<File, File>>()
        try {
            val targetExe: File = if (!installerExeHostPath.isNullOrBlank() && File(installerExeHostPath).isFile) {
                File(installerExeHostPath)
            } else {
                val chosen = when (effectiveMode) {
                    LaunchMode.HID_HELPER -> {
                        listOf(
                            File(prefixDir, "drive_c/Program Files (x86)/VIIPlusLoader"),
                            File(prefixDir, "drive_c/Program Files/VIIPlusLoader"),
                            File(prefixDir, "drive_c/VIIPlusLoader"),
                            appDir,
                        ).firstNotNullOfOrNull {
                            WineRuntimeUtils.findCaseInsensitive(it, "VIIPlusLoader.exe")
                        } ?: WineRuntimeUtils.findCaseInsensitive(appDir, "VCDSLoader.exe")
                    }
                    LaunchMode.SERIAL_HELPER -> {
                        WineRuntimeUtils.findCaseInsensitive(appDir, "VCDSLoader.exe")
                    }
                    else -> null
                } ?: WineRuntimeUtils.findCaseInsensitive(appDir, "VCDS.exe")
                    ?: WineRuntimeUtils.findCaseInsensitive(appDir, "VCDS.exeL")
                    ?: run {
                        onLog("[bionic] ERROR: No target executable or helper found inside ${appDir.absolutePath}")
                        return DirectLaunchOutcome(1, null)
                    }

                if (chosen.name.equals("VCDS.exeL", ignoreCase = true)) {
                    val plainExe = File(chosen.parentFile, "VCDS.exe")
                    if (!plainExe.exists()) {
                        runCatching {
                            Os.link(chosen.absolutePath, plainExe.absolutePath)
                        }.onFailure {
                            chosen.copyTo(plainExe, overwrite = true)
                            runCatching { Os.chmod(plainExe.absolutePath, 0b111_101_101) }
                        }
                        tempLink = plainExe
                    }
                    plainExe
                } else {
                    chosen
                }
            }

            val lower = targetExe.name.lowercase(Locale.US)
            val isLoader = lower == "vcdsloader.exe" || lower == "viiplusloader.exe"
            val effectiveTranslator = WineRuntimeUtils.resolveEffectiveTranslator(
                configured = settings.cpuTranslator,
                targetExeName = targetExe.name,
            )
            if (effectiveTranslator != settings.cpuTranslator) {
                onLog(
                    "[bionic] Auto-selecting ${effectiveTranslator.id} (${effectiveTranslator.hoDll32}) for ${targetExe.name}",
                )
            }
            val effectiveSettings = if (effectiveTranslator != settings.cpuTranslator) {
                settings.copy(cpuTranslator = effectiveTranslator)
            } else {
                settings
            }
            if (effectiveMode == LaunchMode.DIRECT_EXE &&
                ftdiBrokerPort != null &&
                ftdiBrokerPort > 0 &&
                lower == "vcds.exe"
            ) {
                onLog(
                    "[usb] Note: unmodified genuine VCDS.exe verifies Authenticode (WinVerifyTrust) on RT-USB.dll; if refused, use a patched helper or STM32 HID cable.",
                )
            }

            BionicRuntimeBootstrapper.extractShims(context, wineDir)
            val dllDir = targetExe.parentFile ?: appDir
            val resolvedLocale = WineLocaleManager.resolveEffectiveLocale(
                mode = effectiveSettings.localeMode,
                appDir = dllDir,
                targetExe = targetExe,
            )
            WineLocaleManager.syncWinePrefixLocale(
                prefixDir = prefixDir,
                resolved = resolvedLocale,
                onBeforeWrite = { killWineserver(context, effectiveSettings) },
                onLog = onLog,
            )

            if (isLoader) {
                startWineserverLinger(context, effectiveSettings)
            }
            if (isLoader &&
                effectiveSettings.cpuTranslator == CpuTranslator.WOWBOX64 &&
                !effectiveSettings.interpreter
            ) {
                val targetDir = targetExe.parentFile ?: appDir
                val primaryBin = WineRuntimeUtils.findCaseInsensitive(targetDir, "VCDS.exe")
                    ?: WineRuntimeUtils.findCaseInsensitive(targetDir, "VCDS.exeL")
                val parsedBin = primaryBin?.let { PeHeaderParser.parseEntryPage(it) }
                if (parsedBin?.is64Bit == true) {
                    onLog("[bionic] WARNING: ${primaryBin.name} is 64-bit; helpers require 32-bit x86.")
                }
                appliedRange = parsedBin?.box64NoDynarecArg
                if (appliedRange != null) {
                    onLog("[pe] Computed BOX64_NODYNAREC=$appliedRange (HODLL=${effectiveSettings.cpuTranslator.hoDll32})")
                }
            }

            val wineArgs = if (effectiveSettings.geometryPreset.isNotBlank()) {
                listOf("explorer", "/desktop=VagWine,${effectiveSettings.geometryPreset}", targetExe.name)
            } else {
                listOf(targetExe.name)
            }

            if (ftdiBrokerPort != null && ftdiBrokerPort > 0 && dllDir.isDirectory) {
                WineRuntimeUtils.stageFtdiDllOverride(
                    dllDir,
                    File(wineDir, "vagwine-shims/win32/rt-usb.dll"),
                    "RT-USB.dll",
                    swappedDllBackups,
                    onLog,
                )
                WineRuntimeUtils.stageFtdiDllOverride(
                    dllDir,
                    File(wineDir, "vagwine-shims/win64/rtus64.dll"),
                    "RTUS64.dll",
                    swappedDllBackups,
                    onLog,
                )
            }

            val displayDesc = if (x11SocketDir.isNotBlank()) {
                "unix:${x11SocketDir.trimEnd('/')}/X$displayNumber"
            } else {
                "none"
            }
            onLog(
                "[bionic] Launching ${targetExe.name} (HODLL=${effectiveSettings.cpuTranslator.hoDll32}, HODLL64=${effectiveSettings.cpuTranslator.hoDll64}, locale=${resolvedLocale.posixLocale}, DISPLAY=$displayDesc)",
            )
            var rc = runWineCommand(
                context = context,
                settings = effectiveSettings,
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
            waitWineserver(context, effectiveSettings, 0L, onLog)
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

    internal fun waitWineserver(
        context: Context,
        settings: AppSettings,
        timeoutMs: Long = 0L,
        onLog: (String) -> Unit,
    ): Int {
        val wineDir = BionicRuntimeBootstrapper.wineDir(context, settings)
        val serverBin = BionicRuntimeBootstrapper.resolveWineserverBinary(wineDir)
        if (!serverBin.isFile) return 0
        val tmpDir = BionicRuntimeBootstrapper.tmpDir(context)
        val prefixDir = BionicRuntimeBootstrapper.winePrefixDir(context, settings)
        val envMap = buildEnvironmentMap(
            wineDir = wineDir,
            prefixDir = prefixDir,
            tmpDir = tmpDir,
            settings = settings,
        )
        if (settings.cpuTranslator == CpuTranslator.FEXCORE) {
            File(prefixDir.parentFile ?: tmpDir, "fex-cache").mkdirs()
        }
        val pb = ProcessBuilder(serverBin.absolutePath, "-w").redirectErrorStream(true)
        pb.environment().putAll(envMap)
        return WineRuntimeUtils.executeProcess(pb, timeoutMs, null, onLog)
    }

    private fun startWineserverLinger(context: Context, settings: AppSettings) {
        val wineDir = BionicRuntimeBootstrapper.wineDir(context, settings)
        val serverBin = BionicRuntimeBootstrapper.resolveWineserverBinary(wineDir)
        if (!serverBin.isFile) return
        val tmpDir = BionicRuntimeBootstrapper.tmpDir(context)
        val prefixDir = BionicRuntimeBootstrapper.winePrefixDir(context, settings)
        runCatching {
            val pb = ProcessBuilder(serverBin.absolutePath, "-p3").redirectErrorStream(true)
            pb.environment().putAll(
                buildEnvironmentMap(
                    wineDir = wineDir,
                    prefixDir = prefixDir,
                    tmpDir = tmpDir,
                    settings = settings,
                ),
            )
            WineRuntimeUtils.executeProcess(pb, 5_000L, null) {}
        }
    }

    override fun killWineserver(context: Context, settings: AppSettings) {
        val wineDir = BionicRuntimeBootstrapper.wineDir(context, settings)
        val serverBin = BionicRuntimeBootstrapper.resolveWineserverBinary(wineDir)
        val tmpDir = BionicRuntimeBootstrapper.tmpDir(context)
        if (serverBin.isFile) {
            val prefixDir = BionicRuntimeBootstrapper.winePrefixDir(context, settings)
            runCatching {
                val pb = ProcessBuilder(serverBin.absolutePath, "-k").redirectErrorStream(true)
                pb.environment().putAll(
                    buildEnvironmentMap(
                        wineDir = wineDir,
                        prefixDir = prefixDir,
                        tmpDir = tmpDir,
                        settings = settings,
                    ),
                )
                WineRuntimeUtils.executeProcess(pb, 10_000L, null) {}
            }
        }
        tmpDir.listFiles()?.forEach { child ->
            if (child.name.startsWith("server-")) {
                child.deleteRecursively()
            }
        }
        stopAllProcesses(context, settings)
    }

    override fun stopAllProcesses(context: Context, settings: AppSettings): Int {
        val winePath = BionicRuntimeBootstrapper.wineDir(context, settings).absolutePath
        val prefixPath = BionicRuntimeBootstrapper.winePrefixDir(context, settings).absolutePath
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
            }.getOrNull().orEmpty()
            val exePath = runCatching { Os.readlink("/proc/$pid/exe") }.getOrNull().orEmpty()
            if (WineRuntimeUtils.isWineProcessCmdline(cmdline, exePath, winePath, prefixPath)) {
                runCatching {
                    android.os.Process.killProcess(pid)
                    killed++
                }
            }
        }
        return killed
    }
}
