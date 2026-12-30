package io.github.trespssr.vagwine.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.outlined.Build
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.trespssr.vagwine.R
import io.github.trespssr.vagwine.core.LocalStoragePickerHelper
import io.github.trespssr.vagwine.core.LogRepository
import io.github.trespssr.vagwine.model.WallpaperMode
import io.github.trespssr.vagwine.x11.PrebuiltLorieX11Host
import java.io.File

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VagWineApp(viewModel: VagWineViewModel = viewModel()) {
    val context = LocalContext.current
    var tab by rememberSaveable { mutableIntStateOf(0) }
    val settings by viewModel.settings.collectAsState()
    val cables by viewModel.cables.collectAsState()
    val session by viewModel.sessionState.collectAsState()
    val hasCustomWallpaper by viewModel.hasCustomWallpaper.collectAsState()
    val updateState by viewModel.updateState.collectAsState()
    val dismissedUpdateTag by viewModel.dismissedUpdateTag.collectAsState()
    val isUiOperationBusy by viewModel.isUiOperationBusy.collectAsState()
    val snackbarHostState = remember { SnackbarHostState() }
    val noBrowserMessage = stringResource(R.string.error_no_browser)

    LaunchedEffect(Unit) {
        viewModel.uiNotices.collect { msg ->
            snackbarHostState.showSnackbar(msg)
        }
    }

    var activeLocalPickerName by rememberSaveable { mutableStateOf<String?>(null) }
    val activeLocalPicker = activeLocalPickerName?.let { name ->
        LocalPickerKind.entries.firstOrNull { it.name == name }
    }
    var safLaunchedAtMs by remember { mutableLongStateOf(0L) }
    var pendingSafKind by remember { mutableStateOf<LocalPickerKind?>(null) }
    var pendingCreateExportLog by remember { mutableStateOf(false) }

    fun openUrl(url: String) {
        if (!url.startsWith("https://")) return
        try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            viewModel.reportPickerUnavailable(noBrowserMessage)
        } catch (_: Throwable) {
            viewModel.reportPickerUnavailable(noBrowserMessage)
        }
    }

    fun handleSafOpenCancel(kind: LocalPickerKind) {
        val wasQuickCancel = pendingSafKind == kind &&
            (SystemClock.elapsedRealtime() - safLaunchedAtMs) < 450L
        pendingSafKind = null
        if (wasQuickCancel) {
            LogRepository.append("ui", "System picker closed immediately; opening built-in file browser")
            activeLocalPickerName = kind.name
        }
    }

    val installerPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        if (uri != null) {
            pendingSafKind = null
            viewModel.launchInstallerExe(uri)
        } else {
            handleSafOpenCancel(LocalPickerKind.INSTALLER_EXE)
        }
    }

    val extraInstallerPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        if (uri != null) {
            pendingSafKind = null
            viewModel.launchExtraInstaller(uri)
        } else {
            handleSafOpenCancel(LocalPickerKind.EXTRA_INSTALLER)
        }
    }

    val loaderPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        if (uri != null) {
            pendingSafKind = null
            viewModel.importLoaderFile(uri)
        } else {
            handleSafOpenCancel(LocalPickerKind.LOADER_EXE)
        }
    }

    val tarballPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        if (uri != null) {
            pendingSafKind = null
            viewModel.importRootfsTarball(uri)
        } else {
            handleSafOpenCancel(LocalPickerKind.RUNTIME_ARCHIVE)
        }
    }

    val wallpaperPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        if (uri != null) {
            pendingSafKind = null
            viewModel.importCustomWallpaper(uri)
        } else {
            handleSafOpenCancel(LocalPickerKind.WALLPAPER_IMAGE)
        }
    }

    val logExportPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("text/plain"),
    ) { uri: Uri? ->
        val wasQuickCancel = pendingCreateExportLog &&
            (SystemClock.elapsedRealtime() - safLaunchedAtMs) < 450L
        pendingCreateExportLog = false
        if (uri != null) {
            viewModel.exportLogs(uri)
        } else if (wasQuickCancel) {
            LogRepository.append("ui", "System save picker unavailable; saving log directly")
            viewModel.exportLogsDirect()
        }
    }

    var pendingSaveFilePath by rememberSaveable { mutableStateOf<String?>(null) }
    val browserSavePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("*/*"),
    ) { uri: Uri? ->
        val srcPath = pendingSaveFilePath
        pendingSaveFilePath = null
        val wasQuickCancel = (SystemClock.elapsedRealtime() - safLaunchedAtMs) < 450L
        if (uri != null && !srcPath.isNullOrBlank()) {
            viewModel.exportFileToUri(File(srcPath), uri)
        } else if (wasQuickCancel && !srcPath.isNullOrBlank()) {
            LogRepository.append("ui", "System save picker unavailable; saving file directly")
            viewModel.exportFileDirect(File(srcPath))
        }
    }

    fun launchPicker(kind: LocalPickerKind) {
        val safAction = Intent.ACTION_OPEN_DOCUMENT
        val mime = if (kind == LocalPickerKind.WALLPAPER_IMAGE) "image/*" else "*/*"
        val safAvailable = LocalStoragePickerHelper.isSafActionAvailable(context, safAction, mime)
        if (settings.useBuiltInFilePicker || !safAvailable) {
            if (!safAvailable && !settings.useBuiltInFilePicker) {
                LogRepository.append("ui", "System file picker not found; opening built-in file browser")
            }
            activeLocalPickerName = kind.name
            return
        }
        pendingSafKind = kind
        safLaunchedAtMs = SystemClock.elapsedRealtime()
        try {
            when (kind) {
                LocalPickerKind.INSTALLER_EXE -> installerPicker.launch(arrayOf("*/*"))
                LocalPickerKind.EXTRA_INSTALLER -> extraInstallerPicker.launch(arrayOf("*/*"))
                LocalPickerKind.LOADER_EXE -> loaderPicker.launch(arrayOf("*/*"))
                LocalPickerKind.RUNTIME_ARCHIVE -> tarballPicker.launch(arrayOf("*/*"))
                LocalPickerKind.WALLPAPER_IMAGE -> wallpaperPicker.launch(arrayOf("image/*"))
            }
        } catch (_: Throwable) {
            pendingSafKind = null
            LogRepository.append("ui", "System file picker failed to open; opening built-in file browser")
            activeLocalPickerName = kind.name
        }
    }

    fun launchSaveLog() {
        val safAvailable = LocalStoragePickerHelper.isSafActionAvailable(
            context,
            Intent.ACTION_CREATE_DOCUMENT,
            "text/plain",
        )
        if (settings.useBuiltInFilePicker || !safAvailable) {
            viewModel.exportLogsDirect()
            return
        }
        pendingCreateExportLog = true
        safLaunchedAtMs = SystemClock.elapsedRealtime()
        try {
            logExportPicker.launch("obdwine-session-latest.log")
        } catch (_: Throwable) {
            pendingCreateExportLog = false
            viewModel.exportLogsDirect()
        }
    }

    fun launchSaveBrowserFile(file: File) {
        val safAvailable = LocalStoragePickerHelper.isSafActionAvailable(
            context,
            Intent.ACTION_CREATE_DOCUMENT,
            "*/*",
        )
        if (settings.useBuiltInFilePicker || !safAvailable) {
            viewModel.exportFileDirect(file)
            return
        }
        pendingSaveFilePath = file.absolutePath
        safLaunchedAtMs = SystemClock.elapsedRealtime()
        try {
            browserSavePicker.launch(file.name)
        } catch (_: Throwable) {
            pendingSaveFilePath = null
            viewModel.exportFileDirect(file)
        }
    }

    val onSwitch32Bit: () -> Unit = {
        val path = session.installSummary.bundledInstallerPath
        if (path.isNotBlank()) viewModel.installFromLocalExe(path)
    }

    val configuration = LocalConfiguration.current
    val isLandscape = configuration.screenWidthDp > configuration.screenHeightDp

    val tabContent: @Composable () -> Unit = {
        when (tab) {
            0 -> LauncherScreen(
                settings = settings,
                cables = cables,
                session = session,
                updateState = updateState,
                dismissedUpdateTag = dismissedUpdateTag,
                onOpenUpdateUrl = ::openUrl,
                onDismissUpdate = viewModel::dismissUpdateBanner,
                onRefresh = viewModel::refreshEnvironment,
                onGrantUsbPermission = viewModel::requestUsbPermissions,
                onBootstrapRuntime = viewModel::bootstrapNonRootRuntime,
                onInstallWineMono = viewModel::installWineMono,
                onSelectMode = viewModel::setLaunchMode,
                onSelectLocaleMode = viewModel::setLocaleMode,
                onPickInstallerExe = { launchPicker(LocalPickerKind.INSTALLER_EXE) },
                onPickLoaderExe = { launchPicker(LocalPickerKind.LOADER_EXE) },
                onConvertTo32Bit = onSwitch32Bit,
                onLaunch = { viewModel.launchSession(context) },
                onOpenDisplay = { PrebuiltLorieX11Host.bringToForeground(context) },
                onKill = viewModel::killSession,
                isOperationBusy = isUiOperationBusy,
            )
            1 -> SettingsScreen(
                settings = settings,
                session = session,
                hasCustomWallpaper = hasCustomWallpaper,
                updateState = updateState,
                isOperationBusy = isUiOperationBusy,
                onCheckForUpdates = { viewModel.checkForUpdates(manual = true) },
                onOpenUpdateUrl = ::openUrl,
                onBootstrapRuntime = viewModel::bootstrapNonRootRuntime,
                onSelectLocaleMode = viewModel::setLocaleMode,
                onSelectGeometry = viewModel::setGeometryPreset,
                onSelectWallpaperMode = { mode ->
                    if (mode == WallpaperMode.CUSTOM && !hasCustomWallpaper) {
                        launchPicker(LocalPickerKind.WALLPAPER_IMAGE)
                    } else {
                        viewModel.setWallpaperMode(mode)
                    }
                },
                onPickCustomWallpaper = { launchPicker(LocalPickerKind.WALLPAPER_IMAGE) },
                onPickInstallerExe = { launchPicker(LocalPickerKind.INSTALLER_EXE) },
                onPickExtraInstaller = { launchPicker(LocalPickerKind.EXTRA_INSTALLER) },
                onPickLoaderExe = { launchPicker(LocalPickerKind.LOADER_EXE) },
                onSelectTargetExe = viewModel::setCustomTargetExe,
                onSetLaunchArgs = viewModel::setCustomLaunchArgs,
                onConvertTo32Bit = onSwitch32Bit,
                onCleanupCaches = viewModel::cleanupStorageCaches,
                onResetAppFiles = viewModel::cleanInstalledAppFiles,
                onInstallWineMono = viewModel::installWineMono,
                onRemoveWineMono = viewModel::removeWineMono,
                onInstallJetMdac = viewModel::installJetMdac,
                onRemoveJetMdac = viewModel::removeJetMdac,
                onInstallOpenMvciDriver = viewModel::installOpenMvciDriver,
                onRemoveOpenMvciDriver = viewModel::removeOpenMvciDriver,
                onSelectDiagnosticPreset = viewModel::setDiagnosticPreset,
                onSelectFtdiBridgeMode = viewModel::setFtdiBridgeMode,
                onToggleBuiltInFilePicker = viewModel::setUseBuiltInFilePicker,
                onToggleAllowNet = viewModel::setAllowNet,
                onToggleCheckUpdates = viewModel::setCheckUpdatesOnStartup,
                onRequestIgnoreBatteryOptimizations = {
                    val pkgUri = Uri.parse("package:${context.packageName}")
                    val directIntent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, pkgUri)
                    val started = runCatching {
                        context.startActivity(directIntent)
                        true
                    }.getOrDefault(false)
                    if (!started) {
                        runCatching {
                            context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                        }
                    }
                },
                onImportRootfsTarball = { launchPicker(LocalPickerKind.RUNTIME_ARCHIVE) },
            )
            else -> DiagnosticsScreen(
                session = session,
                diagnosticPreset = settings.diagnosticPreset,
                sandboxRoot = remember { viewModel.filesSandboxRoot() },
                resolveQuickFolder = viewModel::resolveQuickFolder,
                onSelectDiagnosticPreset = viewModel::setDiagnosticPreset,
                onRunProbe = viewModel::runProbe,
                onShareLog = viewModel::shareSessionLog,
                onExportLog = { launchSaveLog() },
                onClearLog = viewModel::clearLogs,
                onShareFile = viewModel::shareFile,
                onSaveFile = { file -> launchSaveBrowserFile(file) },
                onDeleteFile = viewModel::deleteReportFile,
                onSelectTargetExe = viewModel::setCustomTargetExe,
                isOperationBusy = isUiOperationBusy,
            )
        }
    }

    if (isLandscape) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = MaterialTheme.colorScheme.surface,
        ) {
            Row(modifier = Modifier.fillMaxSize()) {
                NavigationRail(
                    containerColor = MaterialTheme.colorScheme.surfaceContainer,
                    windowInsets = WindowInsets.safeDrawing.only(
                        WindowInsetsSides.Vertical + WindowInsetsSides.Start,
                    ),
                ) {
                    NavigationRailItem(
                        selected = tab == 0,
                        onClick = { tab = 0 },
                        icon = {
                            Icon(
                                imageVector = if (tab == 0) Icons.Filled.PlayArrow else Icons.Outlined.PlayArrow,
                                contentDescription = stringResource(R.string.nav_home),
                            )
                        },
                        label = { Text(stringResource(R.string.nav_home)) },
                    )
                    NavigationRailItem(
                        selected = tab == 1,
                        onClick = { tab = 1 },
                        icon = {
                            Icon(
                                imageVector = if (tab == 1) Icons.Filled.Settings else Icons.Outlined.Settings,
                                contentDescription = stringResource(R.string.nav_settings),
                            )
                        },
                        label = { Text(stringResource(R.string.nav_settings)) },
                    )
                    NavigationRailItem(
                        selected = tab == 2,
                        onClick = { tab = 2 },
                        icon = {
                            Icon(
                                imageVector = if (tab == 2) Icons.Filled.Build else Icons.Outlined.Build,
                                contentDescription = stringResource(R.string.nav_logs),
                            )
                        },
                        label = { Text(stringResource(R.string.nav_logs)) },
                    )
                }
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .windowInsetsPadding(
                            WindowInsets.safeDrawing.only(
                                WindowInsetsSides.Vertical + WindowInsetsSides.End,
                            ),
                        ),
                ) {
                    tabContent()
                    SnackbarHost(
                        hostState = snackbarHostState,
                        modifier = Modifier.align(Alignment.BottomCenter),
                    )
                }
            }
        }
    } else {
        Scaffold(
            snackbarHost = { SnackbarHost(snackbarHostState) },
            topBar = {
                TopAppBar(
                    title = {
                        Text(
                            text = stringResource(R.string.app_name),
                            fontWeight = FontWeight.Medium,
                        )
                    },
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = MaterialTheme.colorScheme.surface,
                        titleContentColor = MaterialTheme.colorScheme.onSurface,
                    ),
                )
            },
            bottomBar = {
                NavigationBar(
                    containerColor = MaterialTheme.colorScheme.surfaceContainer,
                ) {
                    NavigationBarItem(
                        selected = tab == 0,
                        onClick = { tab = 0 },
                        icon = {
                            Icon(
                                imageVector = if (tab == 0) Icons.Filled.PlayArrow else Icons.Outlined.PlayArrow,
                                contentDescription = stringResource(R.string.nav_home),
                            )
                        },
                        label = { Text(stringResource(R.string.nav_home)) },
                    )
                    NavigationBarItem(
                        selected = tab == 1,
                        onClick = { tab = 1 },
                        icon = {
                            Icon(
                                imageVector = if (tab == 1) Icons.Filled.Settings else Icons.Outlined.Settings,
                                contentDescription = stringResource(R.string.nav_settings),
                            )
                        },
                        label = { Text(stringResource(R.string.nav_settings)) },
                    )
                    NavigationBarItem(
                        selected = tab == 2,
                        onClick = { tab = 2 },
                        icon = {
                            Icon(
                                imageVector = if (tab == 2) Icons.Filled.Build else Icons.Outlined.Build,
                                contentDescription = stringResource(R.string.nav_logs),
                            )
                        },
                        label = { Text(stringResource(R.string.nav_logs)) },
                    )
                }
            },
        ) { innerPadding ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding),
            ) {
                tabContent()
            }
        }
    }

    activeLocalPicker?.let { kind ->
        LocalFilePickerDialog(
            kind = kind,
            onFileSelected = { file ->
                activeLocalPickerName = null
                val uri = Uri.fromFile(file)
                when (kind) {
                    LocalPickerKind.INSTALLER_EXE -> viewModel.launchInstallerExe(uri)
                    LocalPickerKind.EXTRA_INSTALLER -> viewModel.launchExtraInstaller(uri)
                    LocalPickerKind.LOADER_EXE -> viewModel.importLoaderFile(uri)
                    LocalPickerKind.RUNTIME_ARCHIVE -> viewModel.importRootfsTarball(uri)
                    LocalPickerKind.WALLPAPER_IMAGE -> viewModel.importCustomWallpaper(uri)
                }
            },
            onDismiss = { activeLocalPickerName = null },
        )
    }
}
