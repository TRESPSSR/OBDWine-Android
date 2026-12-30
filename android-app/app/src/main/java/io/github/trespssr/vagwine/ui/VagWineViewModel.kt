package io.github.trespssr.vagwine.ui

import android.app.Application
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Environment
import androidx.core.content.FileProvider
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.trespssr.vagwine.BuildConfig
import io.github.trespssr.vagwine.core.AppFileImporter
import io.github.trespssr.vagwine.core.AppPackageStageResult
import io.github.trespssr.vagwine.core.AppFilesBrowser
import io.github.trespssr.vagwine.core.AppUpdateChecker
import io.github.trespssr.vagwine.core.BionicRuntimeBootstrapper
import io.github.trespssr.vagwine.core.CableDetector
import io.github.trespssr.vagwine.core.JetMdacManager
import io.github.trespssr.vagwine.core.LogRepository
import io.github.trespssr.vagwine.core.MvciDriverInstaller
import io.github.trespssr.vagwine.core.QuickFolder
import io.github.trespssr.vagwine.core.RuntimeEngineRegistry
import io.github.trespssr.vagwine.core.SettingsStore
import io.github.trespssr.vagwine.core.UpdateCheckState
import io.github.trespssr.vagwine.core.WallpaperManager
import io.github.trespssr.vagwine.core.WineMonoManager
import io.github.trespssr.vagwine.core.WineRuntimeUtils
import io.github.trespssr.vagwine.model.AppLocaleMode
import io.github.trespssr.vagwine.model.AppSettings
import io.github.trespssr.vagwine.model.CableInfo
import io.github.trespssr.vagwine.model.DiagnosticPreset
import io.github.trespssr.vagwine.model.FtdiBridgeMode
import io.github.trespssr.vagwine.model.LaunchMode
import io.github.trespssr.vagwine.model.SessionState
import io.github.trespssr.vagwine.model.SessionStatus
import io.github.trespssr.vagwine.model.WallpaperMode
import io.github.trespssr.vagwine.service.VagWineSessionService
import io.github.trespssr.vagwine.usb.AndroidUsbManagerTransport
import io.github.trespssr.vagwine.usb.UsbPermissionHelper
import io.github.trespssr.vagwine.x11.EmbeddedX11Runtime
import io.github.trespssr.vagwine.x11.PrebuiltLorieX11Host
import java.io.File
import java.io.OutputStream
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

class VagWineViewModel(application: Application) : AndroidViewModel(application) {
    private val appContext = application.applicationContext
    private val settingsStore = SettingsStore(appContext)
    private val importer = AppFileImporter()
    private val androidUsb = AndroidUsbManagerTransport(appContext)
    private val cableDetector = CableDetector(androidTransport = androidUsb)

    private val _settings = MutableStateFlow(settingsStore.load())
    val settings: StateFlow<AppSettings> = _settings.asStateFlow()

    private val _cables = MutableStateFlow<List<CableInfo>>(emptyList())
    val cables: StateFlow<List<CableInfo>> = _cables.asStateFlow()

    private var refreshJob: Job? = null
    private var cableRefreshJob: Job? = null
    private val hasScannedStorage = AtomicBoolean(false)
    private val lastStorageScanNs = AtomicLong(0L)
    private val busyOperation = AtomicBoolean(false)
    private val _isUiOperationBusy = MutableStateFlow(false)
    val isUiOperationBusy: StateFlow<Boolean> = _isUiOperationBusy.asStateFlow()
    private val _uiNotices = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val uiNotices: SharedFlow<String> = _uiNotices.asSharedFlow()
    private val updateCheckInProgress = AtomicBoolean(false)

    private val _hasCustomWallpaper = MutableStateFlow(false)
    val hasCustomWallpaper: StateFlow<Boolean> = _hasCustomWallpaper.asStateFlow()

    private val _updateState = MutableStateFlow<UpdateCheckState>(UpdateCheckState.Idle)
    val updateState: StateFlow<UpdateCheckState> = _updateState.asStateFlow()

    private val _dismissedUpdateTag = MutableStateFlow(settingsStore.getDismissedUpdateTag())
    val dismissedUpdateTag: StateFlow<String> = _dismissedUpdateTag.asStateFlow()

    val sessionState: StateFlow<SessionState> = VagWineSessionService.sessionState
    val logLines: StateFlow<List<String>> = LogRepository.lines

    init {
        LogRepository.init(appContext)
        viewModelScope.launch {
            VagWineSessionService.lastDetectedTargetExe.collect { detected ->
                if (detected.isNotBlank() && detected != _settings.value.customTargetExePath) {
                    _settings.update { it.copy(customTargetExePath = detected) }
                }
            }
        }
        refreshEnvironment(includeStorageScan = true)
        checkForUpdates(manual = false)
    }

    private suspend fun refreshStatusNowTracked(includeStorageScan: Boolean = true) {
        if (includeStorageScan) {
            lastStorageScanNs.set(System.nanoTime())
            hasScannedStorage.set(true)
        }
        VagWineSessionService.refreshStatusNow(
            appContext,
            _settings.value,
            includeStorageScan = includeStorageScan,
        )
    }

    fun refreshEnvironment(includeStorageScan: Boolean = false) {
        refreshJob?.cancel()
        refreshJob = viewModelScope.launch(Dispatchers.IO) {
            _hasCustomWallpaper.value = WallpaperManager.hasCustomWallpaper(appContext)
            _cables.value = cableDetector.detectAll()
            val shouldScan = includeStorageScan ||
                !hasScannedStorage.get() ||
                (System.nanoTime() - lastStorageScanNs.get()) >= STORAGE_SCAN_TTL_NS
            refreshStatusNowTracked(includeStorageScan = shouldScan)
        }
    }

    fun refreshCablesOnly() {
        cableRefreshJob?.cancel()
        cableRefreshJob = viewModelScope.launch(Dispatchers.IO) {
            _cables.value = cableDetector.detectAll()
        }
    }

    private fun tryAcquireBusy(): Boolean {
        if (sessionState.value.isBusy || sessionState.value.bootstrapProgress != null) return false
        val acquired = busyOperation.compareAndSet(false, true)
        if (acquired) _isUiOperationBusy.value = true
        return acquired
    }

    private fun releaseBusy() {
        busyOperation.set(false)
        _isUiOperationBusy.value = false
    }

    fun requestUsbPermissions() {
        if (!tryAcquireBusy()) return
        viewModelScope.launch(Dispatchers.IO) {
            try {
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
            } finally {
                releaseBusy()
            }
        }
    }

    fun bootstrapNonRootRuntime() {
        if (!tryAcquireBusy()) return
        VagWineSessionService.updateBootstrapProgress(
            if (BuildConfig.BUNDLED_RUNTIME) "Starting offline runtime setup..." else "Starting runtime download...",
        )
        viewModelScope.launch(Dispatchers.IO) {
            val s = _settings.value
            val engine = RuntimeEngineRegistry.forSettings(s)
            try {
                val ok = engine.bootstrapFromNetwork(
                    context = appContext,
                    settings = s,
                    onProgress = { msg -> VagWineSessionService.updateBootstrapProgress(msg) },
                    onLog = { line -> LogRepository.append("bootstrap", line) },
                )
                if (ok) {
                    VagWineSessionService.clearErrorIfIdle()
                } else {
                    VagWineSessionService.updateStatusError("Runtime setup failed — check Logs")
                }
            } finally {
                releaseBusy()
                VagWineSessionService.updateBootstrapProgress(null)
                refreshStatusNowTracked(includeStorageScan = true)
            }
        }
    }

    fun setLaunchMode(mode: LaunchMode) = updateSettings { it.copy(launchMode = mode) }

    fun setGeometryPreset(geometry: String) {
        updateSettings { it.copy(geometryPreset = geometry) }
        viewModelScope.launch(Dispatchers.IO) {
            EmbeddedX11Runtime.persistGeometryPreset(appContext, geometry)
        }
    }

    fun setWallpaperMode(mode: WallpaperMode) {
        updateSettings { it.copy(wallpaperMode = mode) }
        viewModelScope.launch(Dispatchers.IO) {
            EmbeddedX11Runtime.persistWallpaperConfig(appContext, mode)
        }
    }

    fun importCustomWallpaper(uri: Uri) {
        if (!tryAcquireBusy()) return
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val ok = WallpaperManager.importCustomWallpaper(appContext, uri)
                if (ok) {
                    _hasCustomWallpaper.value = true
                    LogRepository.append("wallpaper", "Imported custom background image")
                    setWallpaperMode(WallpaperMode.CUSTOM)
                } else {
                    LogRepository.append("wallpaper", "Failed to decode custom background image")
                    VagWineSessionService.updateStatusError("Failed to read custom wallpaper — check Logs")
                }
            } finally {
                releaseBusy()
            }
        }
    }

    fun setAllowNet(enabled: Boolean) = updateSettings { it.copy(allowNet = enabled) }
    fun setLocaleMode(mode: AppLocaleMode) = updateSettings { it.copy(localeMode = mode) }
    fun setDiagnosticPreset(preset: DiagnosticPreset) = updateSettings { it.copy(diagnosticPreset = preset) }
    fun setFtdiBridgeMode(mode: FtdiBridgeMode) = updateSettings { it.copy(ftdiBridgeMode = mode) }
    fun setUseBuiltInFilePicker(enabled: Boolean) = updateSettings { it.copy(useBuiltInFilePicker = enabled) }
    fun setCheckUpdatesOnStartup(enabled: Boolean) = updateSettings { it.copy(checkUpdatesOnStartup = enabled) }

    fun setCustomTargetExe(exePath: String) {
        updateSettings { it.copy(customTargetExePath = exePath) }
        LogRepository.append("ui", "Selected launch executable: $exePath")
        if (exePath.isNotBlank()) {
            _uiNotices.tryEmit("Launch app: ${File(exePath).name}")
        }
        VagWineSessionService.clearErrorIfIdle()
        refreshEnvironment()
    }

    fun setCustomLaunchArgs(args: String) {
        val sanitized = args.replace("\r", "").replace("\n", "").take(512)
        updateSettings { it.copy(customLaunchArgs = sanitized) }
    }

    private fun updateSettings(transform: (AppSettings) -> AppSettings) {
        val next = _settings.updateAndGet(transform)
        settingsStore.save(next)
    }

    fun launchSession(launcherContext: Context = appContext) {
        if (!tryAcquireBusy()) return
        val currentSettings = _settings.value
        LogRepository.append(
            "ui",
            "Launch requested (mode=${currentSettings.launchMode.id}, screen=${currentSettings.geometryPreset.ifBlank { "fullscreen" }}, wallpaper=${currentSettings.wallpaperMode.id})",
        )
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val devs = androidUsb.findMatchingUsbDevices()
                for (dev in devs) {
                    if (!androidUsb.hasPermission(dev)) {
                        val ok = UsbPermissionHelper.ensurePermission(appContext, dev)
                        LogRepository.append(
                            "usb",
                            "USB permission %04x:%04x -> %s".format(
                                dev.vendorId,
                                dev.productId,
                                if (ok) "GRANTED" else "DENIED",
                            ),
                        )
                    }
                }
                _cables.value = cableDetector.detectAll()
                EmbeddedX11Runtime.persistGeometryPreset(appContext, currentSettings.geometryPreset)
                EmbeddedX11Runtime.persistWallpaperConfig(appContext, currentSettings.wallpaperMode)
                VagWineSessionService.startAction(
                    context = appContext,
                    action = VagWineSessionService.ACTION_LAUNCH,
                    skipUsbPrompt = true,
                )
                val nextState = withTimeoutOrNull(1500L) {
                    sessionState.first {
                        it.status == SessionStatus.STARTING ||
                            it.status == SessionStatus.RUNNING ||
                            it.status == SessionStatus.ERROR
                    }
                }
                if (nextState?.status != SessionStatus.ERROR) {
                    withContext(Dispatchers.Main) {
                        PrebuiltLorieX11Host.bringToForeground(launcherContext)
                    }
                }
            } finally {
                releaseBusy()
            }
        }
    }

    fun killSession() {
        LogRepository.append("ui", "Stop / Reset requested")
        VagWineSessionService.startAction(appContext, VagWineSessionService.ACTION_KILL_SESSION)
    }

    fun runProbe() {
        if (sessionState.value.isBusy || sessionState.value.bootstrapProgress != null || busyOperation.get()) return
        LogRepository.append("ui", "6-stage Probe requested")
        VagWineSessionService.startAction(appContext, VagWineSessionService.ACTION_RUN_PROBE)
    }

    fun openEmbeddedDisplay() {
        PrebuiltLorieX11Host.bringToForeground(appContext)
    }

    fun clearLogs() {
        viewModelScope.launch(Dispatchers.IO) {
            LogRepository.clear()
        }
    }

    fun reportPickerUnavailable(message: String) {
        LogRepository.append("ui", message)
        VagWineSessionService.updateStatusError(message)
    }

    fun cleanupStorageCaches() {
        if (!tryAcquireBusy()) return
        viewModelScope.launch(Dispatchers.IO) {
            val s = _settings.value
            try {
                val engine = RuntimeEngineRegistry.forSettings(s)
                val freed = WineRuntimeUtils.cleanupCachesAndTemp(
                    context = appContext,
                    wineDir = BionicRuntimeBootstrapper.wineDir(appContext, s),
                    prefixDir = engine.winePrefixDir(appContext, s),
                    appDir = engine.appDir(appContext, s),
                    onLog = { LogRepository.append("storage", it) },
                )
                refreshStatusNowTracked(includeStorageScan = true)
                val mb = freed / (1024 * 1024)
                val msg = "Cleaned caches ($mb MB reclaimed)"
                VagWineSessionService.updateStatusMessage(msg)
                _uiNotices.tryEmit(msg)
            } catch (err: Throwable) {
                LogRepository.append("storage", "Cache cleanup error: ${err.message}")
                VagWineSessionService.updateStatusError("Cache cleanup failed — check Logs")
            } finally {
                releaseBusy()
            }
        }
    }

    fun cleanInstalledAppFiles() {
        if (!tryAcquireBusy()) return
        viewModelScope.launch(Dispatchers.IO) {
            val s = _settings.value
            try {
                val engine = RuntimeEngineRegistry.forSettings(s)
                val protectedTopDirs = setOf(
                    "drive_c", "program files", "program files (x86)", "windows", "users", "ross-tech", "apps",
                )
                val primary = BionicRuntimeBootstrapper.resolvePrimaryExe(appContext, s)
                val parent = primary?.parentFile
                val freed = if (primary != null && parent != null &&
                    parent.name.lowercase(Locale.US) in protectedTopDirs
                ) {
                    WineRuntimeUtils.restoreOrphanedFtdiBackups(
                        parent,
                        onLog = { LogRepository.append("storage", it) },
                    )
                    val fileSize = primary.length()
                    if (runCatching { primary.delete() }.getOrDefault(false)) {
                        LogRepository.append("storage", "Removed standalone executable ${primary.name}")
                        fileSize
                    } else {
                        0L
                    }
                } else {
                    WineRuntimeUtils.cleanInstalledAppFiles(
                        appDir = parent ?: engine.appDir(appContext, s),
                        keepHelpers = false,
                        onLog = { LogRepository.append("storage", it) },
                    )
                }
                if (s.customTargetExePath.isNotBlank() && !File(s.customTargetExePath).isFile) {
                    updateSettings { it.copy(customTargetExePath = "", customLaunchArgs = "") }
                }
                refreshStatusNowTracked(includeStorageScan = true)
                val mb = freed / (1024 * 1024)
                val msg = "App files reset ($mb MB reclaimed)"
                VagWineSessionService.updateStatusMessage(msg)
                _uiNotices.tryEmit(msg)
            } catch (err: Throwable) {
                LogRepository.append("storage", "App reset error: ${err.message}")
                VagWineSessionService.updateStatusError("App reset failed — check Logs")
            } finally {
                releaseBusy()
            }
        }
    }

    fun launchInstallerExe(fileUri: Uri) = stageAndLaunchInstaller(fileUri, preservePrimary = false)

    fun launchExtraInstaller(fileUri: Uri) = stageAndLaunchInstaller(fileUri, preservePrimary = true)

    private fun stageAndLaunchInstaller(fileUri: Uri, preservePrimary: Boolean) {
        if (!tryAcquireBusy()) return
        VagWineSessionService.updateBootstrapProgress("Preparing app package...")
        viewModelScope.launch(Dispatchers.IO) {
            val currentSettings = _settings.value
            try {
                runCatching {
                    importer.stageOrImportAppPackage(appContext, fileUri, currentSettings) {
                        LogRepository.append("installer", it)
                    }
                }.onSuccess { result ->
                    when (result) {
                        is AppPackageStageResult.LaunchInstaller -> {
                            VagWineSessionService.updateBootstrapProgress(null)
                            VagWineSessionService.clearErrorIfIdle()
                            VagWineSessionService.startAction(
                                context = appContext,
                                action = VagWineSessionService.ACTION_LAUNCH_INSTALLER,
                                installerPath = result.installerFile.absolutePath,
                                preservePrimary = preservePrimary,
                            )
                        }

                        is AppPackageStageResult.ImportedPortableApp -> {
                            val hasExisting = BionicRuntimeBootstrapper.resolvePrimaryExe(appContext, currentSettings) != null
                            if (!preservePrimary || !hasExisting) {
                                updateSettings { it.copy(customTargetExePath = result.exeFile.absolutePath) }
                            }
                            VagWineSessionService.clearErrorIfIdle()
                            refreshStatusNowTracked(includeStorageScan = true)
                            val msg = "Imported ${result.exeFile.name}"
                            VagWineSessionService.updateStatusMessage(msg)
                            _uiNotices.tryEmit(msg)
                        }

                        is AppPackageStageResult.ImportedHelper -> {
                            VagWineSessionService.clearErrorIfIdle()
                            refreshStatusNowTracked(includeStorageScan = true)
                            val msg = "Imported ${result.exeFile.name}"
                            VagWineSessionService.updateStatusMessage(msg)
                            _uiNotices.tryEmit(msg)
                        }

                        null -> {
                            VagWineSessionService.updateStatusError("Import or install failed — check Logs")
                        }
                    }
                }.onFailure { err ->
                    LogRepository.append("installer", "Installer stage error: ${err.message}")
                    VagWineSessionService.updateStatusError("Import or install failed — check Logs")
                }
            } finally {
                releaseBusy()
                VagWineSessionService.updateBootstrapProgress(null)
            }
        }
    }

    fun installWineMono() {
        if (!tryAcquireBusy()) return
        VagWineSessionService.updateBootstrapProgress("Preparing Wine Mono...")
        viewModelScope.launch(Dispatchers.IO) {
            val s = _settings.value
            try {
                val ok = WineMonoManager.installMono(
                    context = appContext,
                    settings = s,
                    onProgress = { VagWineSessionService.updateBootstrapProgress(it) },
                    onLog = { LogRepository.append("mono", it) },
                )
                if (ok) {
                    VagWineSessionService.clearErrorIfIdle()
                    _uiNotices.tryEmit("Wine Mono ${WineMonoManager.MONO_VERSION} installed")
                } else {
                    VagWineSessionService.updateStatusError("Wine Mono install failed — check Logs")
                }
            } catch (err: Throwable) {
                LogRepository.append("mono", "Install error: ${err.message}")
                VagWineSessionService.updateStatusError("Wine Mono install failed — check Logs")
            } finally {
                releaseBusy()
                VagWineSessionService.updateBootstrapProgress(null)
                refreshStatusNowTracked(includeStorageScan = true)
            }
        }
    }

    fun removeWineMono() {
        if (!tryAcquireBusy()) return
        VagWineSessionService.updateBootstrapProgress("Removing Wine Mono...")
        viewModelScope.launch(Dispatchers.IO) {
            val s = _settings.value
            try {
                val ok = WineMonoManager.removeMono(
                    context = appContext,
                    settings = s,
                    onLog = { LogRepository.append("mono", it) },
                )
                if (ok) {
                    VagWineSessionService.clearErrorIfIdle()
                    _uiNotices.tryEmit("Wine Mono removed")
                } else {
                    VagWineSessionService.updateStatusError("Wine Mono removal failed — check Logs")
                }
            } finally {
                releaseBusy()
                VagWineSessionService.updateBootstrapProgress(null)
                refreshStatusNowTracked(includeStorageScan = true)
            }
        }
    }

    fun installJetMdac() {
        if (!tryAcquireBusy()) return
        VagWineSessionService.updateBootstrapProgress("Preparing Jet 4.0 / MDAC 2.8...")
        viewModelScope.launch(Dispatchers.IO) {
            val s = _settings.value
            try {
                val ok = JetMdacManager.install(
                    context = appContext,
                    settings = s,
                    onProgress = { VagWineSessionService.updateBootstrapProgress(it) },
                    onLog = { LogRepository.append("jet", it) },
                )
                if (ok) {
                    VagWineSessionService.clearErrorIfIdle()
                    _uiNotices.tryEmit("Jet 4.0 / MDAC 2.8 installed")
                } else {
                    VagWineSessionService.updateStatusError("Jet 4.0 / MDAC 2.8 install failed — check Logs")
                }
            } catch (err: Throwable) {
                LogRepository.append("jet", "Install error: ${err.message}")
                VagWineSessionService.updateStatusError("Jet 4.0 / MDAC 2.8 install failed — check Logs")
            } finally {
                releaseBusy()
                VagWineSessionService.updateBootstrapProgress(null)
                refreshStatusNowTracked(includeStorageScan = true)
            }
        }
    }

    fun removeJetMdac() {
        if (!tryAcquireBusy()) return
        VagWineSessionService.updateBootstrapProgress("Removing Jet 4.0 / MDAC 2.8...")
        viewModelScope.launch(Dispatchers.IO) {
            val s = _settings.value
            try {
                val ok = JetMdacManager.remove(
                    context = appContext,
                    settings = s,
                    onLog = { LogRepository.append("jet", it) },
                )
                if (ok) {
                    VagWineSessionService.clearErrorIfIdle()
                    _uiNotices.tryEmit("Jet 4.0 / MDAC 2.8 removed")
                } else {
                    VagWineSessionService.updateStatusError("Jet 4.0 / MDAC 2.8 removal failed — check Logs")
                }
            } finally {
                releaseBusy()
                VagWineSessionService.updateBootstrapProgress(null)
                refreshStatusNowTracked(includeStorageScan = true)
            }
        }
    }

    fun installOpenMvciDriver() {
        if (!tryAcquireBusy()) return
        VagWineSessionService.updateBootstrapProgress("Installing MVCI J2534 driver...")
        viewModelScope.launch(Dispatchers.IO) {
            val s = _settings.value
            try {
                val ok = MvciDriverInstaller.install(
                    context = appContext,
                    settings = s,
                    onProgress = { VagWineSessionService.updateBootstrapProgress(it) },
                    onLog = { LogRepository.append("j2534", it) },
                )
                if (ok) {
                    VagWineSessionService.clearErrorIfIdle()
                    _uiNotices.tryEmit("Open-source MVCI J2534 driver installed")
                } else {
                    VagWineSessionService.updateStatusError("MVCI driver install failed — check Logs")
                }
            } catch (err: Throwable) {
                LogRepository.append("j2534", "Install error: ${err.message}")
                VagWineSessionService.updateStatusError("MVCI driver install failed — check Logs")
            } finally {
                releaseBusy()
                VagWineSessionService.updateBootstrapProgress(null)
                refreshStatusNowTracked(includeStorageScan = true)
            }
        }
    }

    fun removeOpenMvciDriver() {
        if (!tryAcquireBusy()) return
        VagWineSessionService.updateBootstrapProgress("Removing MVCI J2534 driver...")
        viewModelScope.launch(Dispatchers.IO) {
            val s = _settings.value
            try {
                val ok = MvciDriverInstaller.remove(
                    context = appContext,
                    settings = s,
                    onLog = { LogRepository.append("j2534", it) },
                )
                if (ok) {
                    VagWineSessionService.clearErrorIfIdle()
                    _uiNotices.tryEmit("MVCI J2534 driver removed")
                } else {
                    VagWineSessionService.updateStatusError("MVCI driver removal failed — check Logs")
                }
            } finally {
                releaseBusy()
                VagWineSessionService.updateBootstrapProgress(null)
                refreshStatusNowTracked(includeStorageScan = true)
            }
        }
    }

    fun importLoaderFile(fileUri: Uri) {
        if (!tryAcquireBusy()) return
        viewModelScope.launch(Dispatchers.IO) {
            val s = _settings.value
            try {
                runCatching {
                    importer.importSingleFileToAppDir(appContext, fileUri, s) {
                        LogRepository.append("import", it)
                    }
                }.onSuccess { imported ->
                    if (imported != null) {
                        val isHelper = WineRuntimeUtils.isHelperExeName(imported.name)
                        if (!isHelper && imported.name.endsWith(".exe", ignoreCase = true)) {
                            updateSettings { it.copy(customTargetExePath = imported.absolutePath) }
                        }
                        VagWineSessionService.clearErrorIfIdle()
                        refreshEnvironment(includeStorageScan = true)
                    } else {
                        VagWineSessionService.updateStatusError("Import failed — check Logs")
                    }
                }.onFailure { err ->
                    LogRepository.append("import", "Helper import error: ${err.message}")
                    VagWineSessionService.updateStatusError("Import failed — check Logs")
                }
            } finally {
                releaseBusy()
            }
        }
    }

    fun installFromLocalExe(exePath: String) {
        if (exePath.isBlank()) return
        if (sessionState.value.isBusy || sessionState.value.bootstrapProgress != null || busyOperation.get()) return
        VagWineSessionService.startAction(
            context = appContext,
            action = VagWineSessionService.ACTION_LAUNCH_INSTALLER,
            installerPath = exePath,
        )
    }

    fun importRootfsTarball(fileUri: Uri) {
        if (!tryAcquireBusy()) return
        VagWineSessionService.updateBootstrapProgress("Importing runtime archive...")
        viewModelScope.launch(Dispatchers.IO) {
            val s = _settings.value
            try {
                runCatching {
                    importer.importRootfsTarball(
                        context = appContext,
                        fileUri = fileUri,
                        settings = s,
                        onLog = { LogRepository.append("runtime", it) },
                    )
                }.onSuccess { ok ->
                    if (ok) {
                        VagWineSessionService.clearErrorIfIdle()
                        refreshStatusNowTracked(includeStorageScan = true)
                    } else {
                        VagWineSessionService.updateStatusError("Runtime archive import failed — check Logs")
                    }
                }.onFailure { err ->
                    LogRepository.append("rootfs", "Archive import error: ${err.message}")
                    VagWineSessionService.updateStatusError("Backup import failed — check Logs")
                }
            } finally {
                releaseBusy()
                VagWineSessionService.updateBootstrapProgress(null)
            }
        }
    }

    private fun openTruncatingOutputStream(targetUri: Uri): OutputStream? =
        runCatching { appContext.contentResolver.openOutputStream(targetUri, "wt") }.getOrNull()
            ?: appContext.contentResolver.openOutputStream(targetUri)

    fun exportLogs(targetUri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                openTruncatingOutputStream(targetUri)?.use { out ->
                    out.write(LogRepository.snapshotText().toByteArray(Charsets.UTF_8))
                } ?: error("Could not open destination URI")
            }.onSuccess {
                LogRepository.append("ui", "Exported diagnostic log")
                _uiNotices.tryEmit("Exported diagnostic log")
            }.onFailure { err ->
                LogRepository.append("ui", "Export failed: ${err.message}")
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun resolveDirectExportDir(): File? {
        val downloads = runCatching {
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        }.getOrNull()
        if (downloads != null && (downloads.isDirectory || downloads.mkdirs()) && downloads.canWrite()) {
            return downloads
        }
        val appExports = appContext.getExternalFilesDir("exports") ?: File(appContext.filesDir, "exports")
        if (appExports.isDirectory || appExports.mkdirs()) return appExports
        return null
    }

    fun exportLogsDirect() {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                val dstDir = resolveDirectExportDir() ?: error("No writable export folder")
                val outFile = File(dstDir, "obdwine-session-latest.log")
                outFile.writeBytes(LogRepository.snapshotText().toByteArray(Charsets.UTF_8))
                MediaScannerConnection.scanFile(appContext, arrayOf(outFile.absolutePath), arrayOf("text/plain"), null)
                outFile
            }.onSuccess { outFile ->
                LogRepository.append("ui", "Saved to ${outFile.absolutePath}")
                _uiNotices.tryEmit("Saved ${outFile.name}")
            }.onFailure { err ->
                LogRepository.append("ui", "Export failed: ${err.message}")
                VagWineSessionService.updateStatusError("Export failed — check storage permission")
            }
        }
    }

    fun exportFileDirect(sourceFile: File) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                val sandbox = AppFilesBrowser.resolveSandboxRoot(appContext)
                if (!sourceFile.isFile || !AppFilesBrowser.isInsideSandbox(sourceFile, sandbox)) {
                    error("File outside app sandbox")
                }
                val dstDir = resolveDirectExportDir() ?: error("No writable export folder")
                val outFile = File(dstDir, sourceFile.name)
                sourceFile.inputStream().use { inp ->
                    outFile.outputStream().use { out -> inp.copyTo(out) }
                }
                MediaScannerConnection.scanFile(appContext, arrayOf(outFile.absolutePath), null, null)
                outFile
            }.onSuccess { outFile ->
                LogRepository.append("ui", "Saved to ${outFile.absolutePath}")
                _uiNotices.tryEmit("Saved ${outFile.name}")
            }.onFailure { err ->
                LogRepository.append("ui", "Save failed (${sourceFile.name}): ${err.message}")
                VagWineSessionService.updateStatusError("Save failed — check storage permission")
            }
        }
    }

    fun shareSessionLog() {
        viewModelScope.launch(Dispatchers.IO) {
            val chooser = runCatching {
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
                    putExtra(Intent.EXTRA_SUBJECT, "OBDWine session-latest.log")
                    clipData = ClipData.newRawUri("OBDWine session-latest.log", uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                Intent.createChooser(shareIntent, "Share Session Log").apply {
                    clipData = ClipData.newRawUri("OBDWine session-latest.log", uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            }.getOrElse { err ->
                LogRepository.append("ui", "Share failed: ${err.message}")
                return@launch
            }
            withContext(Dispatchers.Main) {
                runCatching { appContext.startActivity(chooser) }
                    .onFailure { err -> LogRepository.append("ui", "Share failed: ${err.message}") }
            }
        }
    }

    fun filesSandboxRoot(): File = AppFilesBrowser.resolveSandboxRoot(appContext)

    fun resolveQuickFolder(folder: QuickFolder): File =
        AppFilesBrowser.resolveQuickFolder(appContext, _settings.value, folder)

    fun shareFile(file: File) {
        viewModelScope.launch(Dispatchers.IO) {
            val chooser = runCatching {
                val sandbox = AppFilesBrowser.resolveSandboxRoot(appContext)
                if (!file.isFile || !AppFilesBrowser.isInsideSandbox(file, sandbox)) return@launch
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
                    clipData = ClipData.newRawUri(file.name, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                Intent.createChooser(shareIntent, file.name).apply {
                    clipData = ClipData.newRawUri(file.name, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            }.getOrElse { err ->
                LogRepository.append("ui", "Share file failed (${file.name}): ${err.message}")
                return@launch
            }
            withContext(Dispatchers.Main) {
                runCatching { appContext.startActivity(chooser) }
                    .onFailure { err -> LogRepository.append("ui", "Share file failed (${file.name}): ${err.message}") }
            }
        }
    }

    fun exportFileToUri(sourceFile: File, targetUri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                val sandbox = AppFilesBrowser.resolveSandboxRoot(appContext)
                if (!sourceFile.isFile || !AppFilesBrowser.isInsideSandbox(sourceFile, sandbox)) {
                    error("File outside app sandbox")
                }
                openTruncatingOutputStream(targetUri)?.use { out ->
                    sourceFile.inputStream().use { inp -> inp.copyTo(out) }
                } ?: error("Could not open destination URI")
            }.onSuccess {
                LogRepository.append("ui", "Saved ${sourceFile.name}")
                _uiNotices.tryEmit("Saved ${sourceFile.name}")
            }.onFailure { err ->
                LogRepository.append("ui", "Save failed (${sourceFile.name}): ${err.message}")
            }
        }
    }

    fun deleteReportFile(file: File): Boolean {
        if (sessionState.value.isBusy) return false
        val sandbox = AppFilesBrowser.resolveSandboxRoot(appContext)
        if (AppFilesBrowser.isProtectedBinary(file, sandbox)) return false
        val deleted = runCatching { file.delete() }.getOrDefault(false)
        if (deleted) {
            LogRepository.append("ui", "Deleted ${file.name}")
            refreshEnvironment(includeStorageScan = true)
        }
        return deleted
    }

    fun checkForUpdates(manual: Boolean) {
        if (!manual) {
            if (!_settings.value.checkUpdatesOnStartup) return
            val elapsed = System.currentTimeMillis() - settingsStore.getLastUpdateCheckMs()
            if (elapsed < AppUpdateChecker.AUTO_CHECK_INTERVAL_MS) return
        }
        if (!updateCheckInProgress.compareAndSet(false, true)) return

        if (manual) {
            settingsStore.setDismissedUpdateTag("")
            _dismissedUpdateTag.value = ""
            _updateState.value = UpdateCheckState.Checking
        }

        viewModelScope.launch(Dispatchers.IO) {
            try {
                val result = AppUpdateChecker.checkForUpdates(
                    currentVersion = BuildConfig.VERSION_NAME,
                    bundledRuntime = BuildConfig.BUNDLED_RUNTIME,
                    force = manual,
                )
                when (result) {
                    is UpdateCheckState.UpdateAvailable,
                    is UpdateCheckState.UpToDate -> {
                        settingsStore.setLastUpdateCheckMs(System.currentTimeMillis())
                        _updateState.value = result
                    }
                    is UpdateCheckState.Failed -> {
                        if (manual) {
                            _updateState.value = result
                        }
                    }
                    UpdateCheckState.Idle,
                    UpdateCheckState.Checking -> Unit
                }
            } finally {
                updateCheckInProgress.set(false)
            }
        }
    }

    fun dismissUpdateBanner(tagName: String) {
        settingsStore.setDismissedUpdateTag(tagName)
        _dismissedUpdateTag.value = tagName
    }

    companion object {
        private val STORAGE_SCAN_TTL_NS = TimeUnit.SECONDS.toNanos(60L)
    }
}
