package io.github.trespssr.vagwine.core

import android.content.Context
import android.system.Os
import io.github.trespssr.vagwine.model.AppInstallSummary
import io.github.trespssr.vagwine.model.AppSettings
import io.github.trespssr.vagwine.model.DiagnosticPreset
import io.github.trespssr.vagwine.model.LaunchMode
import io.github.trespssr.vagwine.usb.NativePty
import java.io.File
import java.nio.file.Files
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit

object BionicArm64ecEngine : RuntimeEngine {
    override val engineName: String = "Wine 11.18"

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
        ftdiSessionTokenHex: String? = null,
        serialCtrlSocketPath: String? = null,
        extraOverrides: String? = null,
        posixLocale: String = "C.UTF-8",
        fontConfigFile: File = File(tmpDir, "vcds-fonts.conf"),
        wineDebugOverride: String? = null,
    ): Map<String, String> {
        val env = linkedMapOf<String, String>()
        val homeDir = File(prefixDir.parentFile ?: tmpDir, "wine-home")
        val wineUnixLib = File(wineDir, "lib/wine/aarch64-unix").absolutePath
        val runtimeLib = File(wineDir, "lib").absolutePath
        val fexCache = File(prefixDir.parentFile ?: tmpDir, "fex-cache")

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

        env["HODLL"] = BionicRuntimeBootstrapper.FEX_HO_DLL_32
        env["HODLL64"] = BionicRuntimeBootstrapper.FEX_HO_DLL_64

        env["VCDS_BLOCK_ROSSTECH"] = if (settings.allowNet) "0" else "1"
        env["VAGWINE_ALLOW_NET"] = if (settings.allowNet) "1" else "0"

        if (!hidSocketPath.isNullOrBlank()) {
            env["VCDS_HID_SOCK"] = hidSocketPath
            env["VAGWINE_HID_SOCK"] = hidSocketPath
        }
        if (!serialCtrlSocketPath.isNullOrBlank()) {
            env["VAGWINE_SERIAL_CTRL_SOCK"] = serialCtrlSocketPath
        }
        if (ftdiBrokerPort != null && ftdiBrokerPort > 0) {
            env["VAGWINE_FTDI_PORT"] = ftdiBrokerPort.toString()
            if (!ftdiSessionTokenHex.isNullOrBlank()) {
                env["VAGWINE_FTDI_TOKEN"] = ftdiSessionTokenHex
            }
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

        env["XDG_CACHE_HOME"] = fexCache.absolutePath
        env["FEX_MULTIBLOCK"] = "1"
        env["FEX_TSOENABLED"] = "1"
        env["FEX_HALFBARRIERTSOENABLED"] = "0"
        if (settings.diagnosticPreset == DiagnosticPreset.LOADER_CRASH) {
            env["FEX_OUTPUTLOG"] = "stderr"
        } else {
            env["FEX_SILENTLOG"] = "1"
        }

        return env
    }

    private fun startWithLowTimerSlack(pb: ProcessBuilder): Process {
        val prevSlack = NativePty.getTimerSlackNs()
        NativePty.setTimerSlackNs(1L)
        return try {
            pb.start()
        } finally {
            if (prevSlack > 0L) {
                NativePty.setTimerSlackNs(prevSlack)
            }
        }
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
        ftdiSessionTokenHex: String?,
        serialCtrlSocketPath: String?,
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
        ftdiSessionTokenHex = ftdiSessionTokenHex,
        serialCtrlSocketPath = serialCtrlSocketPath,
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
        ftdiSessionTokenHex: String? = null,
        serialCtrlSocketPath: String? = null,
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
        File(prefixDir.parentFile ?: tmpDir, "wine-home").mkdirs()
        File(prefixDir.parentFile ?: tmpDir, "fex-cache").mkdirs()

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
                ftdiSessionTokenHex = ftdiSessionTokenHex,
                serialCtrlSocketPath = serialCtrlSocketPath,
                extraOverrides = extraOverrides,
                posixLocale = posixLocale,
                fontConfigFile = fontConf,
                wineDebugOverride = wineDebugOverride,
            ),
        )
        return WineRuntimeUtils.executeProcess(
            pb = pb,
            timeoutMs = timeoutMs,
            onProcessStarted = onProcessStarted,
            onLog = onLog,
            startProcess = ::startWithLowTimerSlack,
        )
    }

    internal fun parseLaunchArgs(raw: String): List<String> {
        if (raw.isBlank()) return emptyList()
        val args = mutableListOf<String>()
        val buf = StringBuilder()
        var inDouble = false
        var inSingle = false
        var hasToken = false
        var i = 0
        while (i < raw.length) {
            val ch = raw[i]
            when {
                inDouble -> {
                    if (ch == '\\' && i + 1 < raw.length && raw[i + 1] == '"') {
                        buf.append('"')
                        i += 2
                        continue
                    } else if (ch == '"') {
                        inDouble = false
                    } else {
                        buf.append(ch)
                    }
                }
                inSingle -> {
                    if (ch == '\'') {
                        inSingle = false
                    } else {
                        buf.append(ch)
                    }
                }
                ch.isWhitespace() -> {
                    if (hasToken) {
                        args += buf.toString()
                        buf.setLength(0)
                        hasToken = false
                    }
                }
                ch == '"' -> {
                    inDouble = true
                    hasToken = true
                }
                ch == '\'' -> {
                    inSingle = true
                    hasToken = true
                }
                else -> {
                    buf.append(ch)
                    hasToken = true
                }
            }
            i++
        }
        if (hasToken) {
            args += buf.toString()
        }
        return args
    }

    internal fun buildTargetWineArgs(
        targetName: String,
        geometryPreset: String,
        extraArgs: List<String> = emptyList(),
    ): List<String> {
        if (targetName.endsWith(".reg", ignoreCase = true)) {
            return listOf("regedit", "/S", targetName)
        }
        val baseCmd = if (targetName.endsWith(".msi", ignoreCase = true)) {
            listOf("msiexec", "/i", targetName)
        } else {
            listOf(targetName) + extraArgs
        }
        return if (geometryPreset.isNotBlank()) {
            listOf("explorer", "/desktop=OBDWine,$geometryPreset") + baseCmd
        } else {
            baseCmd
        }
    }

    override fun launchTargetApp(
        context: Context,
        settings: AppSettings,
        effectiveMode: LaunchMode,
        displayNumber: Int,
        x11SocketDir: String,
        hidSocketPath: String?,
        ftdiBrokerPort: Int?,
        ftdiSessionTokenHex: String?,
        com1SlavePath: String?,
        serialCtrlSocketPath: String?,
        installerExeHostPath: String?,
        onProcessStarted: (Process) -> Unit,
        onLog: (String) -> Unit,
    ): DirectLaunchOutcome {
        val wineDir = BionicRuntimeBootstrapper.wineDir(context, settings)
        val prefixDir = BionicRuntimeBootstrapper.winePrefixDir(context, settings)
        if (!WineRuntimeUtils.isWinePrefixReady(prefixDir)) {
            onLog("[bionic] Wine prefix incomplete; initializing Wine 11.18 prefix before launch...")
            BionicRuntimeBootstrapper.ensureWinePrefixInitialized(context, settings, onLog)
        } else {
            // Reclaim duplicate DLL copies & cached tarball once on existing installs after update.
            val dedupMarker = File(prefixDir, ".vagwine-dedup-attempted")
            val sys32Kernel = File(prefixDir, "drive_c/windows/system32/kernel32.dll").toPath()
            if (!Files.isSymbolicLink(sys32Kernel) && !dedupMarker.isFile) {
                killWineserver(context, settings)
                WineRuntimeUtils.deduplicatePrefixDlls(wineDir, prefixDir, onLog)
                runCatching { dedupMarker.writeText("1", Charsets.UTF_8) }
            }
            WineRuntimeUtils.cleanupDownloadCache(context, onLog)
        }
        val appDir = BionicRuntimeBootstrapper.resolveVcdsDir(context, settings)
        val syswow64Dir = File(prefixDir, "drive_c/windows/syswow64")
        val system32Dir = File(prefixDir, "drive_c/windows/system32")
        val passThruDirs = WineRuntimeUtils.discoverPassThruDriverDirs(prefixDir)
        WineRuntimeUtils.restoreOrphanedFtdiBackups(appDir, onLog)
        WineRuntimeUtils.restoreOrphanedFtdiBackups(syswow64Dir, onLog)
        WineRuntimeUtils.restoreOrphanedFtdiBackups(system32Dir, onLog)
        for (ptDir in passThruDirs) {
            WineRuntimeUtils.restoreOrphanedFtdiBackups(ptDir, onLog)
        }
        cleanupOrphanTempExeMarker(appDir)

        var tempLink: File? = null
        var tempLinkMarker: File? = null
        val swappedDllBackups = mutableListOf<Pair<File, File>>()
        val ftdiOwnerToken = UUID.randomUUID().toString()
        val stagedDllDirs = linkedSetOf<File>()
        val isInstallerRun = !installerExeHostPath.isNullOrBlank() && File(installerExeHostPath).isFile
        val primaryCandidate = if (!isInstallerRun) {
            BionicRuntimeBootstrapper.resolvePrimaryExe(context, settings)
        } else {
            null
        }
        val rossRootCanon = runCatching { File(prefixDir, "drive_c/Ross-Tech").canonicalPath }.getOrNull()
        val primaryCanon = primaryCandidate?.let { runCatching { it.canonicalPath }.getOrNull() }
        val isCustomNonVcdsAuto = !isInstallerRun &&
            settings.launchMode == LaunchMode.AUTO &&
            settings.customTargetExePath.isNotBlank() &&
            primaryCandidate != null &&
            (rossRootCanon == null || primaryCanon == null || !primaryCanon.startsWith(rossRootCanon + File.separator)) &&
            !primaryCandidate.name.lowercase(Locale.US).startsWith("vcds")
        val launchEffectiveMode = if (isCustomNonVcdsAuto) LaunchMode.DIRECT_EXE else effectiveMode
        try {
            val targetExe: File = if (isInstallerRun) {
                File(installerExeHostPath!!)
            } else {
                val chosen = when (launchEffectiveMode) {
                    LaunchMode.HID_HELPER -> {
                        WineRuntimeUtils.findHidHelperExe(prefixDir, appDir)
                    }
                    LaunchMode.SERIAL_HELPER -> {
                        WineRuntimeUtils.findSerialHelperExe(appDir)
                    }
                    else -> null
                } ?: primaryCandidate
                    ?: WineRuntimeUtils.findCaseInsensitive(appDir, "VCDS.exe")
                    ?: WineRuntimeUtils.findCaseInsensitive(appDir, "VCDS.exeL")
                    ?: run {
                        onLog("[bionic] ERROR: No target executable or helper found inside ${appDir.absolutePath}")
                        return DirectLaunchOutcome(1)
                    }

                if (chosen.name.equals("VCDS.exeL", ignoreCase = true)) {
                    val plainExe = File(chosen.parentFile, "VCDS.exe")
                    val marker = File(chosen.parentFile, ".vagwine-temp-exe")
                    if (!plainExe.exists()) {
                        runCatching { marker.writeText("1", Charsets.UTF_8) }
                        tempLinkMarker = marker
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
            val isLoader = WineRuntimeUtils.isHelperExeName(targetExe.name)
            if (isLoader) {
                onLog("[bionic] Resolved helper executable: ${targetExe.absolutePath}")
            }
            if (!isInstallerRun &&
                launchEffectiveMode == LaunchMode.DIRECT_EXE &&
                ftdiBrokerPort != null &&
                ftdiBrokerPort > 0 &&
                lower == "vcds.exe"
            ) {
                onLog(
                    "[usb] Note: unmodified genuine VCDS.exe verifies Authenticode (WinVerifyTrust) on RT-USB.dll; if refused, use a patched helper or STM32 HID cable.",
                )
            }
            if (!isInstallerRun &&
                launchEffectiveMode == LaunchMode.DIRECT_EXE &&
                !hidSocketPath.isNullOrBlank() &&
                !settings.allowNet
            ) {
                onLog(
                    "[net] Note: Online Access is off in Settings; genuine HID interfaces may need it for registration or firmware checks.",
                )
            }

            BionicRuntimeBootstrapper.extractShims(context, wineDir)
            val targetParent = targetExe.parentFile ?: appDir
            val dllDir = if (!isInstallerRun && isLoader && appDir.isDirectory) appDir else targetParent
            if (targetParent.canonicalPath != appDir.canonicalPath) {
                WineRuntimeUtils.restoreOrphanedFtdiBackups(targetParent, onLog)
                cleanupOrphanTempExeMarker(targetParent)
            }
            WineSerialPortRegistry.syncCom1Port(
                prefixDir = prefixDir,
                slavePath = if (isInstallerRun) null else com1SlavePath,
                onBeforeWrite = { killWineserver(context, settings) },
                onLog = onLog,
            )
            val resolvedLocale = WineLocaleManager.resolveEffectiveLocale(
                mode = settings.localeMode,
                appDir = dllDir,
                targetExe = targetExe,
            )
            WineLocaleManager.syncWinePrefixLocale(
                prefixDir = prefixDir,
                resolved = resolvedLocale,
                onBeforeWrite = { killWineserver(context, settings) },
                onLog = onLog,
            )
            WallpaperManager.syncWineDesktopWallpaper(
                context = context,
                prefixDir = prefixDir,
                settings = settings,
                onBeforeWrite = { killWineserver(context, settings) },
                onLog = onLog,
            )

            if (isLoader) {
                val primaryBin = BionicRuntimeBootstrapper.resolvePrimaryExe(context, settings)
                    ?: WineRuntimeUtils.findCaseInsensitive(targetParent, "VCDS.exe")
                    ?: WineRuntimeUtils.findCaseInsensitive(targetParent, "VCDS.exeL")
                if (primaryBin != null && PeHeaderParser.parseEntryPage(primaryBin)?.is64Bit == true) {
                    onLog("[bionic] WARNING: ${primaryBin.name} is 64-bit; helpers require 32-bit x86.")
                }
                startWineserverLinger(context, settings, posixLocale = resolvedLocale.posixLocale)
            }

            val launchArgs = if (!isInstallerRun && !isLoader) {
                parseLaunchArgs(settings.customLaunchArgs)
            } else {
                emptyList()
            }
            val wineArgs = buildTargetWineArgs(targetExe.name, settings.geometryPreset, launchArgs)
            val hasFtdiBroker = !isInstallerRun && ftdiBrokerPort != null && ftdiBrokerPort > 0
            val rt32Shim = File(wineDir, "vagwine-shims/win32/rt-usb.dll")
            val mvci32Shim = File(wineDir, "vagwine-shims/win32/mvci32.dll")
            val rt64Shim = File(wineDir, "vagwine-shims/win64/rtus64.dll")

            if (hasFtdiBroker && dllDir.isDirectory) {
                stagedDllDirs += dllDir
                WineRuntimeUtils.stageFtdiDllOverride(
                    dllDir,
                    rt32Shim,
                    "RT-USB.dll",
                    swappedDllBackups,
                    onLog,
                    ownerToken = ftdiOwnerToken,
                    sync = false,
                )
                WineRuntimeUtils.stageFtdiDllOverride(
                    dllDir,
                    rt64Shim,
                    "RTUS64.dll",
                    swappedDllBackups,
                    onLog,
                    ownerToken = ftdiOwnerToken,
                    sync = false,
                )
                val existingFtd2xx = WineRuntimeUtils.findCaseInsensitive(dllDir, "ftd2xx.dll")
                if (existingFtd2xx != null) {
                    val is64 = PeHeaderParser.isPe64Bit(existingFtd2xx) == true
                    WineRuntimeUtils.stageFtdiDllOverride(
                        dllDir,
                        if (is64) rt64Shim else rt32Shim,
                        "ftd2xx.dll",
                        swappedDllBackups,
                        onLog,
                        ownerToken = ftdiOwnerToken,
                        sync = false,
                    )
                }
                val standardFtdiNames = setOf("rt-usb.dll", "rtus64.dll", "ftd2xx.dll")
                val customDllCandidates = dllDir.listFiles()
                    ?.filter {
                        it.isFile &&
                            it.name.endsWith(".dll", ignoreCase = true) &&
                            it.name.lowercase(Locale.US) !in standardFtdiNames
                    }
                    ?.sortedBy { it.name.lowercase(Locale.US) }
                    .orEmpty()
                for (dll in customDllCandidates) {
                    val inspection = PeHeaderParser.inspectFtdiD2xxDll(dll) ?: continue
                    if (inspection.isPureFtdiD2xx) {
                        onLog(
                            "[usb] Detected custom FTDI D2XX DLL: ${dll.name} (${if (inspection.is64Bit) "64-bit" else "32-bit"}, ${inspection.exportCount} FT_* exports)",
                        )
                        WineRuntimeUtils.stageFtdiDllOverride(
                            dllDir,
                            if (inspection.is64Bit) rt64Shim else rt32Shim,
                            dll.name,
                            swappedDllBackups,
                            onLog,
                            ownerToken = ftdiOwnerToken,
                            sync = false,
                        )
                    } else if (inspection.hasCoreFtdiExports) {
                        onLog(
                            "[usb] Skipping hybrid FTDI DLL ${dll.name} (non-FT_* exports: ${inspection.nonFtdiSample.joinToString(",")})",
                        )
                    }
                }
            }
            val extraSystemFtdiNames = listOf("vdusb.dll", "vdusb64.dll", "ftd2xx64.dll")
            if (hasFtdiBroker && syswow64Dir.isDirectory) {
                stagedDllDirs += syswow64Dir
                WineRuntimeUtils.stageFtdiDllOverride(
                    syswow64Dir,
                    rt32Shim,
                    "ftd2xx.dll",
                    swappedDllBackups,
                    onLog,
                    ownerToken = ftdiOwnerToken,
                    sync = false,
                )
                stageExistingCustomFtdiDlls(
                    syswow64Dir,
                    extraSystemFtdiNames,
                    rt32Shim,
                    rt64Shim,
                    swappedDllBackups,
                    ftdiOwnerToken,
                    onLog,
                )
            }
            if (hasFtdiBroker && system32Dir.isDirectory) {
                stagedDllDirs += system32Dir
                WineRuntimeUtils.stageFtdiDllOverride(
                    system32Dir,
                    rt64Shim,
                    "ftd2xx.dll",
                    swappedDllBackups,
                    onLog,
                    ownerToken = ftdiOwnerToken,
                    sync = false,
                )
                stageExistingCustomFtdiDlls(
                    system32Dir,
                    extraSystemFtdiNames,
                    rt32Shim,
                    rt64Shim,
                    swappedDllBackups,
                    ftdiOwnerToken,
                    onLog,
                )
            }
            val stagedCanons = stagedDllDirs.mapNotNullTo(HashSet()) {
                runCatching { it.canonicalPath }.getOrNull()
            }
            if (hasFtdiBroker && passThruDirs.isNotEmpty()) {
                for (ptDir in passThruDirs) {
                    val ptCanon = runCatching { ptDir.canonicalPath }.getOrNull() ?: continue
                    if (ptCanon in stagedCanons) continue
                    val existingPtFtd2xx = WineRuntimeUtils.findCaseInsensitive(ptDir, "ftd2xx.dll")
                    val hasExtra = extraSystemFtdiNames.any {
                        WineRuntimeUtils.findCaseInsensitive(ptDir, it) != null
                    }
                    if (existingPtFtd2xx == null && !hasExtra) continue
                    stagedDllDirs += ptDir
                    stagedCanons += ptCanon
                    if (existingPtFtd2xx != null) {
                        val is64 = PeHeaderParser.isPe64Bit(existingPtFtd2xx) == true
                        onLog(
                            "[usb] Bridging J2534 FTDI DLL in ${ptDir.name}: ${existingPtFtd2xx.name} (${if (is64) "64-bit" else "32-bit"})",
                        )
                        WineRuntimeUtils.stageFtdiDllOverride(
                            ptDir,
                            if (is64) rt64Shim else rt32Shim,
                            existingPtFtd2xx.name,
                            swappedDllBackups,
                            onLog,
                            ownerToken = ftdiOwnerToken,
                            sync = false,
                        )
                    }
                    stageExistingCustomFtdiDlls(
                        ptDir,
                        extraSystemFtdiNames,
                        rt32Shim,
                        rt64Shim,
                        swappedDllBackups,
                        ftdiOwnerToken,
                        onLog,
                    )
                }
            }
            if (!isInstallerRun && passThruDirs.isNotEmpty() && mvci32Shim.isFile) {
                for (ptDir in passThruDirs) {
                    val existingMvci = WineRuntimeUtils.findCaseInsensitive(ptDir, "mvci32.dll") ?: continue
                    if (PeHeaderParser.isPe64Bit(existingMvci) == true) continue
                    if (!PeHeaderParser.hasWinLicensePacker(existingMvci)) continue
                    val ptCanon = runCatching { ptDir.canonicalPath }.getOrNull()
                    if (ptCanon != null && stagedCanons.add(ptCanon)) {
                        stagedDllDirs += ptDir
                    }
                    onLog(
                        "[j2534] Replacing WinLicense-packed ${existingMvci.name} in ${ptDir.name} with open-source mvci32.dll shim",
                    )
                    WineRuntimeUtils.stageFtdiDllOverride(
                        ptDir,
                        mvci32Shim,
                        existingMvci.name,
                        swappedDllBackups,
                        onLog,
                        ownerToken = ftdiOwnerToken,
                        sync = false,
                    )
                }
            }

            val displayDesc = if (x11SocketDir.isNotBlank()) {
                "unix:${x11SocketDir.trimEnd('/')}/X$displayNumber"
            } else {
                "none"
            }
            val argsSuffix = if (launchArgs.isNotEmpty()) ", args=$launchArgs" else ""
            onLog(
                "[bionic] Launching ${targetExe.name}$argsSuffix (HODLL=${BionicRuntimeBootstrapper.FEX_HO_DLL_32}, HODLL64=${BionicRuntimeBootstrapper.FEX_HO_DLL_64}, locale=${resolvedLocale.posixLocale}, DISPLAY=$displayDesc)",
            )
            var rc = runWineCommand(
                context = context,
                settings = settings,
                wineArgs = wineArgs,
                workingDir = targetExe.parentFile,
                displayNumber = displayNumber,
                x11SocketDir = x11SocketDir,
                hidSocketPath = hidSocketPath,
                ftdiBrokerPort = ftdiBrokerPort,
                ftdiSessionTokenHex = ftdiSessionTokenHex,
                serialCtrlSocketPath = serialCtrlSocketPath,
                extraOverrides = if (hasFtdiBroker) "winemenubuilder.exe=d;ftd2xx=n" else null,
                posixLocale = resolvedLocale.posixLocale,
                onProcessStarted = onProcessStarted,
                onLog = onLog,
            )
            waitWineserver(
                context = context,
                settings = settings,
                timeoutMs = 0L,
                onProcessStarted = onProcessStarted,
                onLog = onLog,
            )
            return DirectLaunchOutcome(rc)
        } finally {
            if (swappedDllBackups.isNotEmpty()) {
                for (dir in stagedDllDirs) {
                    WineRuntimeUtils.restoreOrphanedFtdiBackups(
                        dir,
                        onLog,
                        isCleanTeardown = true,
                        ownerToken = ftdiOwnerToken,
                    )
                }
            }
            tempLink?.let { runCatching { it.delete() } }
            tempLinkMarker?.let { runCatching { it.delete() } }
        }
    }

    private fun cleanupOrphanTempExeMarker(dir: File) {
        if (!dir.isDirectory) return
        val marker = File(dir, ".vagwine-temp-exe")
        if (!marker.isFile) return
        val backupExe = WineRuntimeUtils.findCaseInsensitive(dir, "VCDS.exeL")
        if (backupExe?.isFile == true) {
            WineRuntimeUtils.findCaseInsensitive(dir, "VCDS.exe")?.let { runCatching { it.delete() } }
        }
        runCatching { marker.delete() }
    }

    internal fun waitWineserver(
        context: Context,
        settings: AppSettings,
        timeoutMs: Long = 0L,
        onLog: (String) -> Unit,
        onProcessStarted: ((Process) -> Unit)? = null,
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
        File(prefixDir.parentFile ?: tmpDir, "fex-cache").mkdirs()
        val pb = ProcessBuilder(serverBin.absolutePath, "-w").redirectErrorStream(true)
        pb.environment().putAll(envMap)
        return WineRuntimeUtils.executeProcess(
            pb = pb,
            timeoutMs = timeoutMs,
            onProcessStarted = onProcessStarted,
            onLog = onLog,
            startProcess = ::startWithLowTimerSlack,
        )
    }

    private fun startWineserverLinger(
        context: Context,
        settings: AppSettings,
        posixLocale: String = "C.UTF-8",
    ) {
        val wineDir = BionicRuntimeBootstrapper.wineDir(context, settings)
        val serverBin = BionicRuntimeBootstrapper.resolveWineserverBinary(wineDir)
        if (!serverBin.isFile) return
        val tmpDir = BionicRuntimeBootstrapper.tmpDir(context)
        val prefixDir = BionicRuntimeBootstrapper.winePrefixDir(context, settings)
        runCatching {
            val pb = ProcessBuilder(serverBin.absolutePath, "-p3")
                .redirectOutput(ProcessBuilder.Redirect.to(File("/dev/null")))
                .redirectError(ProcessBuilder.Redirect.to(File("/dev/null")))
            pb.environment().putAll(
                buildEnvironmentMap(
                    wineDir = wineDir,
                    prefixDir = prefixDir,
                    tmpDir = tmpDir,
                    settings = settings,
                    posixLocale = posixLocale,
                ),
            )
            val proc = startWithLowTimerSlack(pb)
            if (!proc.waitFor(5L, TimeUnit.SECONDS)) {
                proc.destroyForcibly()
            }
        }
    }

    override fun killWineserver(context: Context, settings: AppSettings) {
        val wineDir = BionicRuntimeBootstrapper.wineDir(context, settings)
        val serverBin = BionicRuntimeBootstrapper.resolveWineserverBinary(wineDir)
        if (!serverBin.isFile) return
        val tmpDir = BionicRuntimeBootstrapper.tmpDir(context)
        val prefixDir = BionicRuntimeBootstrapper.winePrefixDir(context, settings)
        runCatching {
            val pb = ProcessBuilder(serverBin.absolutePath, "-k")
                .redirectOutput(ProcessBuilder.Redirect.to(File("/dev/null")))
                .redirectError(ProcessBuilder.Redirect.to(File("/dev/null")))
            pb.environment().putAll(
                buildEnvironmentMap(
                    wineDir = wineDir,
                    prefixDir = prefixDir,
                    tmpDir = tmpDir,
                    settings = settings,
                ),
            )
            val proc = pb.start()
            if (!proc.waitFor(5L, TimeUnit.SECONDS)) {
                proc.destroyForcibly()
            }
        }
    }

    override fun stopAllProcesses(context: Context, settings: AppSettings): Int {
        killWineserver(context, settings)
        val wineDirPath = BionicRuntimeBootstrapper.wineDir(context, settings).absolutePath
        val prefixDirPath = BionicRuntimeBootstrapper.winePrefixDir(context, settings).absolutePath
        var killed = 0
        val myPid = android.os.Process.myPid()
        val procEntries = File("/proc").listFiles() ?: return 0
        for (entry in procEntries) {
            val pid = entry.name.toIntOrNull() ?: continue
            if (pid == myPid) continue
            val exePath = runCatching { Os.readlink(File(entry, "exe").absolutePath) }.getOrDefault("")
            val cmdline = runCatching {
                File(entry, "cmdline").readBytes().toString(Charsets.UTF_8).replace('\u0000', ' ')
            }.getOrDefault("")
            if (WineRuntimeUtils.isWineProcessCmdline(cmdline, exePath, wineDirPath, prefixDirPath)) {
                runCatching {
                    android.os.Process.killProcess(pid)
                    killed++
                }
            }
        }
        return killed
    }

    private fun stageExistingCustomFtdiDlls(
        dir: File,
        names: List<String>,
        rt32Shim: File,
        rt64Shim: File,
        swappedDllBackups: MutableList<Pair<File, File>>,
        ftdiOwnerToken: String?,
        onLog: (String) -> Unit,
    ) {
        for (name in names) {
            val found = WineRuntimeUtils.findCaseInsensitive(dir, name) ?: continue
            val inspection = PeHeaderParser.inspectFtdiD2xxDll(found) ?: continue
            if (inspection.isPureFtdiD2xx) {
                onLog(
                    "[usb] Detected custom FTDI D2XX DLL: ${found.name} (${if (inspection.is64Bit) "64-bit" else "32-bit"}, ${inspection.exportCount} FT_* exports)",
                )
                WineRuntimeUtils.stageFtdiDllOverride(
                    dir,
                    if (inspection.is64Bit) rt64Shim else rt32Shim,
                    found.name,
                    swappedDllBackups,
                    onLog,
                    ownerToken = ftdiOwnerToken,
                    sync = false,
                )
            } else if (inspection.hasCoreFtdiExports) {
                onLog(
                    "[usb] Skipping hybrid FTDI DLL ${found.name} (non-FT_* exports: ${inspection.nonFtdiSample.joinToString(",")})",
                )
            }
        }
    }
}
