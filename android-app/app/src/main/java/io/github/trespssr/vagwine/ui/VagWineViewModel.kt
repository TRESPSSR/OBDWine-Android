package io.github.trespssr.vagwine.ui

import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.trespssr.vagwine.BuildConfig
import io.github.trespssr.vagwine.core.CableDetector
import io.github.trespssr.vagwine.core.LogRepository
import io.github.trespssr.vagwine.core.NonRootRuntimeBootstrapper
import io.github.trespssr.vagwine.core.RootShell
import io.github.trespssr.vagwine.core.SettingsStore
import io.github.trespssr.vagwine.core.AppFileImporter
import io.github.trespssr.vagwine.model.AppSettings
import io.github.trespssr.vagwine.model.CableInfo
import io.github.trespssr.vagwine.model.DiagnosticPreset
import io.github.trespssr.vagwine.model.ExecutionBackend
import io.github.trespssr.vagwine.model.LaunchMode
import io.github.trespssr.vagwine.model.SessionState
import io.github.trespssr.vagwine.model.X11Preference
import io.github.trespssr.vagwine.service.VagWineSessionService
import io.github.trespssr.vagwine.shizuku.ShizukuHelper
import io.github.trespssr.vagwine.usb.AndroidUsbManagerTransport
import io.github.trespssr.vagwine.usb.RootSysfsUsbTransport
import io.github.trespssr.vagwine.usb.UsbPermissionHelper
import io.github.trespssr.vagwine.x11.TermuxX11Host
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

class VagWineViewModel(application: Application) : AndroidViewModel(application) {
    private val appContext = application.applicationContext
    private val settingsStore = SettingsStore(appContext)
    private val rootShell = RootShell()
    private val importer = AppFileImporter(rootShell)
    private val androidUsb = AndroidUsbManagerTransport(appContext)
    private val rootUsb = RootSysfsUsbTransport(rootShell)
    private val cableDetector = CableDetector(androidTransport = androidUsb, rootTransport = rootUsb)
    private val shizukuHelper = ShizukuHelper(appContext)

    private val _settings = MutableStateFlow(settingsStore.load())
    val settings: StateFlow<AppSettings> = _settings.asStateFlow()

    private val _cables = MutableStateFlow<List<CableInfo>>(emptyList())
    val cables: StateFlow<List<CableInfo>> = _cables.asStateFlow()

    val sessionState: StateFlow<SessionState> = VagWineSessionService.sessionState
    val logLines: StateFlow<List<String>> = LogRepository.lines

    init {
        LogRepository.init(appContext)
        refreshEnvironment()
    }

    fun refreshEnvironment() {
        viewModelScope.launch {
            val s = _settings.value
            _cables.value = cableDetector.detectAll(includeRoot = s.useRootBackend)
            VagWineSessionService.refreshStatusNow(appContext, rootShell, s)
        }
    }

    fun refreshCablesOnly() {
        viewModelScope.launch {
            _cables.value = cableDetector.detectAll(includeRoot = _settings.value.useRootBackend)
        }
    }

    fun refreshShizukuStatus() {
        VagWineSessionService.updateShizukuStatus(shizukuHelper.queryStatus())
    }

    fun requestUsbPermissions() {
        viewModelScope.launch {
            val devs = androidUsb.findMatchingUsbDevices()
            if (devs.isEmpty()) {
                LogRepository.append("usb", "No matching USB OTG diagnostic device attached")
                return@launch
            }
            for (dev in devs) {
                if (!androidUsb.hasPermission(dev)) {
                    val ok = UsbPermissionHelper.ensurePermission(appContext, dev)
                    LogRepository.append(
                        "usb",
                        "USB permission %04x:%04x -> %s".format(dev.vendorId, dev.productId, if (ok) "GRANTED" else "DENIED"),
                    )
                }
            }
            refreshCablesOnly()
        }
    }

    fun bootstrapNonRootRuntime() {
        viewModelScope.launch {
            val s = _settings.value
            try {
                if (s.useRootBackend) {
                    runRootRepair(s)
                    return@launch
                }
                VagWineSessionService.updateBootstrapProgress("Starting runtime download...")
                val ok = NonRootRuntimeBootstrapper.bootstrapFromNetwork(
                    context = appContext,
                    settings = s,
                    onProgress = { msg -> VagWineSessionService.updateBootstrapProgress(msg) },
                    onLog = { line -> LogRepository.append("bootstrap", line) },
                )
                if (!ok) {
                    VagWineSessionService.updateStatusError("Runtime setup failed — check Logs")
                }
            } finally {
                VagWineSessionService.updateBootstrapProgress(null)
                VagWineSessionService.refreshStatusNow(appContext, rootShell, s)
            }
        }
    }

    private suspend fun runRootRepair(settings: io.github.trespssr.vagwine.model.AppSettings) {
        VagWineSessionService.updateBootstrapProgress("Checking root access...")
        if (rootShell.detectSuArgs() == null) {
            LogRepository.append("bootstrap", "Root access via su is not granted")
            VagWineSessionService.updateStatusError("Root access via su is required for Root Chroot mode")
            return
        }

        val rootfs = settings.normalizedRootfsPath.trimEnd('/')
        val stageShims = java.io.File(appContext.cacheDir, "root-shims-stage").apply {
            deleteRecursively()
            mkdirs()
        }
        try {
            VagWineSessionService.updateBootstrapProgress("Preparing XKB and compatibility shims...")
            NonRootRuntimeBootstrapper.extractShimsToDir(appContext, stageShims)
            val xkbDir = NonRootRuntimeBootstrapper.ensureXkbDataAvailable(appContext) {
                LogRepository.append("bootstrap", it)
            }
            val xkbSrc = xkbDir?.absolutePath.orEmpty()
            val wineBin = "${rootfs}${settings.wineDir}/bin/wine"
            val repairScript = """
                ROOTFS=${rootShell.shellQuote(rootfs)}
                SHIM_STAGE=${rootShell.shellQuote(stageShims.absolutePath)}
                XKB_SRC=${rootShell.shellQuote(xkbSrc)}
                XKB_HOST="/data/local/vcds-x11/xkb"
                WINE_BIN=${rootShell.shellQuote(wineBin)}
                mkdir -p "${'$'}ROOTFS/opt/vagwine-shims"
                cp -a "${'$'}SHIM_STAGE"/. "${'$'}ROOTFS/opt/vagwine-shims/"
                chmod -R 755 "${'$'}ROOTFS/opt/vagwine-shims"
                chown -R 0:0 "${'$'}ROOTFS/opt/vagwine-shims"
                if [ -n "${'$'}XKB_SRC" ] && [ -d "${'$'}XKB_SRC" ]; then
                  mkdir -p "${'$'}XKB_HOST"
                  cp -a "${'$'}XKB_SRC"/. "${'$'}XKB_HOST/"
                  chmod -R a+rX "${'$'}XKB_HOST"
                  chown -R 0:0 "${'$'}XKB_HOST"
                  if [ -d "${'$'}ROOTFS/usr/share" ]; then
                    mkdir -p "${'$'}ROOTFS/usr/share/X11/xkb"
                    cp -a "${'$'}XKB_SRC"/. "${'$'}ROOTFS/usr/share/X11/xkb/"
                    chmod -R a+rX "${'$'}ROOTFS/usr/share/X11/xkb"
                    chown -R 0:0 "${'$'}ROOTFS/usr/share/X11/xkb"
                  fi
                fi
                BOX64_OK=0
                { [ -x "${'$'}ROOTFS/usr/local/bin/box64" ] || [ -x "${'$'}ROOTFS/usr/bin/box64" ]; } && BOX64_OK=1
                WINE_OK=0
                [ -x "${'$'}WINE_BIN" ] && WINE_OK=1
                printf 'REPAIR_OK box64=%s wine=%s\n' "${'$'}BOX64_OK" "${'$'}WINE_OK"
            """.trimIndent()
            val res = rootShell.exec(repairScript, timeoutSeconds = 30L)
            res.stdout.lineSequence().filter { it.isNotBlank() }.forEach { LogRepository.append("bootstrap", it) }
            res.stderr.lineSequence().filter { it.isNotBlank() }.forEach { LogRepository.append("bootstrap", it) }
            if (res.exitCode != 0) {
                VagWineSessionService.updateStatusError("Root engine repair failed — check Logs")
                return
            }
            if (!res.stdout.contains("box64=1") || !res.stdout.contains("wine=1")) {
                LogRepository.append(
                    "bootstrap",
                    "Rootfs at $rootfs is missing Box64 or Wine 11.18. Import a rootfs tarball backup in Settings or switch to Standard (No Root) mode.",
                )
                VagWineSessionService.updateStatusError("Root chroot incomplete at $rootfs — check Logs")
            } else {
                LogRepository.append("bootstrap", "Root chroot repair finished (shims and XKB updated)")
            }
        } finally {
            stageShims.deleteRecursively()
        }
    }

    fun applyShizukuPhantomFix() {
        viewModelScope.launch {
            val result = shizukuHelper.disablePhantomProcessKiller()
            LogRepository.append("shizuku", result.lastResult)
            VagWineSessionService.updateShizukuStatus(result)
        }
    }

    fun setLaunchMode(mode: LaunchMode) = updateSettings { it.copy(launchMode = mode) }
    fun setGeometryPreset(geometry: String) = updateSettings { it.copy(geometryPreset = geometry) }
    fun setSafeDynarec(enabled: Boolean) = updateSettings {
        it.copy(safeDynarec = enabled, interpreter = if (enabled) false else it.interpreter)
    }
    fun setInterpreter(enabled: Boolean) = updateSettings {
        it.copy(interpreter = enabled, safeDynarec = if (enabled) false else it.safeDynarec)
    }
    fun setAllowNet(enabled: Boolean) = updateSettings { it.copy(allowNet = enabled) }
    fun setRootfsPath(path: String) = updateSettings { it.copy(rootfsPath = path) }
    fun setX11Preference(pref: X11Preference) = updateSettings { it.copy(x11Preference = pref) }
    fun setExecutionBackend(backend: ExecutionBackend) = updateSettings { it.copy(executionBackend = backend) }
    fun setDiagnosticPreset(preset: DiagnosticPreset) = updateSettings { it.copy(diagnosticPreset = preset) }

    private fun updateSettings(transform: (AppSettings) -> AppSettings) {
        val next = transform(_settings.value)
        _settings.value = next
        settingsStore.save(next)
        viewModelScope.launch {
            _cables.value = cableDetector.detectAll(includeRoot = next.useRootBackend)
            VagWineSessionService.refreshStatusNow(appContext, rootShell, next)
        }
    }

    fun launchSession() {
        LogRepository.append(
            "ui",
            "Launch requested (backend=${_settings.value.executionBackend.id}, mode=${_settings.value.launchMode.id}, diag=${_settings.value.diagnosticPreset.id})",
        )
        VagWineSessionService.startAction(appContext, VagWineSessionService.ACTION_LAUNCH)
    }

    fun killSession() {
        LogRepository.append("ui", "Kill / Reset requested")
        VagWineSessionService.startAction(appContext, VagWineSessionService.ACTION_KILL_SESSION)
    }

    fun runProbe() {
        LogRepository.append("ui", "6-stage Probe requested")
        VagWineSessionService.startAction(appContext, VagWineSessionService.ACTION_RUN_PROBE)
    }

    fun openTermuxX11Fallback() {
        TermuxX11Host(rootShell).bringToForeground(appContext)
    }

    fun clearLogs() = LogRepository.clear()

    fun importAppFolder(treeUri: Uri) {
        viewModelScope.launch {
            val s = _settings.value
            runCatching {
                importer.importAppFolder(
                    context = appContext,
                    treeUri = treeUri,
                    rootfs = s.effectiveRootfsPath(appContext),
                    winePrefix = s.winePrefix,
                    useRoot = s.useRootBackend,
                    onLog = { LogRepository.append("import", it) },
                )
            }.onSuccess { ok ->
                if (ok) VagWineSessionService.refreshStatusNow(appContext, rootShell, s)
            }.onFailure { err ->
                LogRepository.append("import", "Folder import error: ${err.message}")
                VagWineSessionService.updateStatusError("Folder import failed — check Logs")
            }
        }
    }

    fun launchInstallerExe(fileUri: Uri) {
        viewModelScope.launch {
            runCatching {
                importer.stageInstallerExe(appContext, fileUri) {
                    LogRepository.append("installer", it)
                }
            }.onSuccess { staged ->
                if (staged != null) {
                    VagWineSessionService.startAction(
                        context = appContext,
                        action = VagWineSessionService.ACTION_LAUNCH_INSTALLER,
                        installerPath = staged.absolutePath,
                    )
                }
            }.onFailure { err ->
                LogRepository.append("installer", "Installer stage error: ${err.message}")
                VagWineSessionService.updateStatusError("Installer stage failed — check Logs")
            }
        }
    }

    fun importLoaderFile(fileUri: Uri) {
        viewModelScope.launch {
            val s = _settings.value
            runCatching {
                importer.importSingleFileToAppDir(appContext, fileUri, s) {
                    LogRepository.append("import", it)
                }
            }.onSuccess { imported ->
                if (imported != null) {
                    refreshEnvironment()
                } else {
                    VagWineSessionService.updateStatusError("Helper import failed — check Logs")
                }
            }.onFailure { err ->
                LogRepository.append("import", "Helper import error: ${err.message}")
                VagWineSessionService.updateStatusError("Helper import failed — check Logs")
            }
        }
    }

    fun installFromLocalExe(exePath: String) {
        if (exePath.isBlank()) return
        VagWineSessionService.startAction(
            context = appContext,
            action = VagWineSessionService.ACTION_LAUNCH_INSTALLER,
            installerPath = exePath,
        )
    }

    fun importRootfsTarball(fileUri: Uri) {
        viewModelScope.launch {
            val s = _settings.value
            runCatching {
                importer.importRootfsTarball(
                    context = appContext,
                    fileUri = fileUri,
                    rootfs = s.effectiveRootfsPath(appContext),
                    useRoot = s.useRootBackend,
                    onLog = { LogRepository.append("rootfs", it) },
                )
            }.onSuccess { ok ->
                if (ok) VagWineSessionService.refreshStatusNow(appContext, rootShell, s)
            }.onFailure { err ->
                LogRepository.append("rootfs", "Archive import error: ${err.message}")
                VagWineSessionService.updateStatusError("Backup import failed — check Logs")
            }
        }
    }

    fun exportLogs(targetUri: Uri) {
        viewModelScope.launch {
            runCatching {
                appContext.contentResolver.openOutputStream(targetUri)?.use { out ->
                    out.write(LogRepository.snapshotText().toByteArray(Charsets.UTF_8))
                }
            }.onSuccess {
                LogRepository.append("ui", "Exported diagnostic log")
            }.onFailure { err ->
                LogRepository.append("ui", "Export failed: ${err.message}")
            }
        }
    }

    fun shareSessionLog() {
        runCatching {
            val logFile = LogRepository.sessionLogFile(appContext)
            if (!logFile.exists()) {
                logFile.writeText(LogRepository.snapshotText(), Charsets.UTF_8)
            }
            val uri = FileProvider.getUriForFile(
                appContext,
                "${BuildConfig.APPLICATION_ID}.fileprovider",
                logFile,
            )
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, "VagWine-Android session-latest.log")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val chooser = Intent.createChooser(shareIntent, "Share Session Log").apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            appContext.startActivity(chooser)
        }.onFailure { err ->
            LogRepository.append("ui", "Share failed: ${err.message}")
        }
    }
}
