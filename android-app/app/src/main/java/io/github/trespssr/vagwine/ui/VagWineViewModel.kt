package io.github.trespssr.vagwine.ui

import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.trespssr.vagwine.BuildConfig
import io.github.trespssr.vagwine.core.AppFileImporter
import io.github.trespssr.vagwine.core.AppFilesBrowser
import io.github.trespssr.vagwine.core.CableDetector
import io.github.trespssr.vagwine.core.LogRepository
import io.github.trespssr.vagwine.core.QuickFolder
import io.github.trespssr.vagwine.core.RuntimeEngineRegistry
import io.github.trespssr.vagwine.core.SettingsStore
import java.io.File
import io.github.trespssr.vagwine.model.AppLocaleMode
import io.github.trespssr.vagwine.model.AppSettings
import io.github.trespssr.vagwine.model.CableInfo
import io.github.trespssr.vagwine.model.CpuTranslator
import io.github.trespssr.vagwine.model.DiagnosticPreset
import io.github.trespssr.vagwine.model.ExecutionBackend
import io.github.trespssr.vagwine.model.LaunchMode
import io.github.trespssr.vagwine.model.SessionState
import io.github.trespssr.vagwine.model.X11Preference
import io.github.trespssr.vagwine.service.VagWineSessionService
import io.github.trespssr.vagwine.shizuku.ShizukuHelper
import io.github.trespssr.vagwine.usb.AndroidUsbManagerTransport
import io.github.trespssr.vagwine.usb.UsbPermissionHelper
import io.github.trespssr.vagwine.x11.PrebuiltLorieX11Host
import io.github.trespssr.vagwine.x11.TermuxX11Host
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

class VagWineViewModel(application: Application) : AndroidViewModel(application) {
    private val appContext = application.applicationContext
    private val settingsStore = SettingsStore(appContext)
    private val importer = AppFileImporter()
    private val androidUsb = AndroidUsbManagerTransport(appContext)
    private val cableDetector = CableDetector(androidTransport = androidUsb)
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
            _cables.value = cableDetector.detectAll()
            VagWineSessionService.refreshStatusNow(appContext, s)
        }
    }

    fun refreshCablesOnly() {
        viewModelScope.launch {
            _cables.value = cableDetector.detectAll()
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
            val engine = RuntimeEngineRegistry.forSettings(s)
            try {
                VagWineSessionService.updateBootstrapProgress("Starting runtime download...")
                val ok = engine.bootstrapFromNetwork(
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
                VagWineSessionService.refreshStatusNow(appContext, s)
            }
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
    fun setLocaleMode(mode: AppLocaleMode) = updateSettings { it.copy(localeMode = mode) }
    fun setX11Preference(pref: X11Preference) = updateSettings { it.copy(x11Preference = pref) }
    fun setExecutionBackend(backend: ExecutionBackend) = updateSettings { it.copy(executionBackend = backend) }
    fun setCpuTranslator(translator: CpuTranslator) = updateSettings { it.copy(cpuTranslator = translator) }
    fun setDiagnosticPreset(preset: DiagnosticPreset) = updateSettings { it.copy(diagnosticPreset = preset) }

    private fun updateSettings(transform: (AppSettings) -> AppSettings) {
        val next = transform(_settings.value)
        _settings.value = next
        settingsStore.save(next)
        viewModelScope.launch {
            _cables.value = cableDetector.detectAll()
            VagWineSessionService.refreshStatusNow(appContext, next)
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

    fun openEmbeddedDisplay() {
        PrebuiltLorieX11Host().bringToForeground(appContext)
    }

    fun openTermuxX11Fallback() {
        TermuxX11Host().bringToForeground(appContext)
    }

    fun clearLogs() = LogRepository.clear()

    fun importAppFolder(treeUri: Uri) {
        viewModelScope.launch {
            val s = _settings.value
            runCatching {
                importer.importAppFolder(
                    context = appContext,
                    treeUri = treeUri,
                    settings = s,
                    onLog = { LogRepository.append("import", it) },
                )
            }.onSuccess { ok ->
                if (ok) VagWineSessionService.refreshStatusNow(appContext, s)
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
                    settings = s,
                    onLog = { LogRepository.append("runtime", it) },
                )
            }.onSuccess { ok ->
                if (ok) VagWineSessionService.refreshStatusNow(appContext, s)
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
                putExtra(Intent.EXTRA_SUBJECT, "VagWine session-latest.log")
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

    fun filesSandboxRoot(): File = AppFilesBrowser.resolveSandboxRoot(appContext)

    fun resolveQuickFolder(folder: QuickFolder): File =
        AppFilesBrowser.resolveQuickFolder(appContext, _settings.value, folder)

    fun shareFile(file: File) {
        runCatching {
            val sandbox = AppFilesBrowser.resolveSandboxRoot(appContext)
            if (!file.isFile || !AppFilesBrowser.isInsideSandbox(file, sandbox)) return
            val uri = FileProvider.getUriForFile(
                appContext,
                "${BuildConfig.APPLICATION_ID}.fileprovider",
                file,
            )
            val mime = if (AppFilesBrowser.isViewableTextFile(file.name)) "text/plain" else "application/octet-stream"
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = mime
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, file.name)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val chooser = Intent.createChooser(shareIntent, file.name).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            appContext.startActivity(chooser)
        }.onFailure { err ->
            LogRepository.append("ui", "Share file failed (${file.name}): ${err.message}")
        }
    }

    fun exportFileToUri(sourceFile: File, targetUri: Uri) {
        viewModelScope.launch {
            runCatching {
                val sandbox = AppFilesBrowser.resolveSandboxRoot(appContext)
                if (!sourceFile.isFile || !AppFilesBrowser.isInsideSandbox(sourceFile, sandbox)) {
                    error("File outside app sandbox")
                }
                appContext.contentResolver.openOutputStream(targetUri)?.use { out ->
                    sourceFile.inputStream().use { inp -> inp.copyTo(out) }
                } ?: error("Could not open destination URI")
            }.onSuccess {
                LogRepository.append("ui", "Saved ${sourceFile.name}")
            }.onFailure { err ->
                LogRepository.append("ui", "Save failed (${sourceFile.name}): ${err.message}")
            }
        }
    }

    fun deleteReportFile(file: File): Boolean {
        val sandbox = AppFilesBrowser.resolveSandboxRoot(appContext)
        if (AppFilesBrowser.isProtectedBinary(file, sandbox)) return false
        val deleted = runCatching { file.delete() }.getOrDefault(false)
        if (deleted) {
            LogRepository.append("ui", "Deleted ${file.name}")
        }
        return deleted
    }
}
