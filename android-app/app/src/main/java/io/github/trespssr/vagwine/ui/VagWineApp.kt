package io.github.trespssr.vagwine.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.ManagedActivityResultLauncher
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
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
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.trespssr.vagwine.R
import io.github.trespssr.vagwine.model.WallpaperMode
import io.github.trespssr.vagwine.x11.PrebuiltLorieX11Host
import java.io.File

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VagWineApp(viewModel: VagWineViewModel = viewModel()) {
    val context = LocalContext.current
    var tab by remember { mutableIntStateOf(0) }
    val settings by viewModel.settings.collectAsState()
    val cables by viewModel.cables.collectAsState()
    val session by viewModel.sessionState.collectAsState()
    val logLines by viewModel.logLines.collectAsState()
    val hasCustomWallpaper by viewModel.hasCustomWallpaper.collectAsState()
    val updateState by viewModel.updateState.collectAsState()
    val dismissedUpdateTag by viewModel.dismissedUpdateTag.collectAsState()
    val noPickerMessage = stringResource(R.string.error_no_file_picker)
    val noBrowserMessage = stringResource(R.string.error_no_browser)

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

    fun <T> safeLaunch(picker: ManagedActivityResultLauncher<T, *>, input: T) {
        try {
            picker.launch(input)
        } catch (_: ActivityNotFoundException) {
            viewModel.reportPickerUnavailable(noPickerMessage)
        } catch (_: Throwable) {
            viewModel.reportPickerUnavailable(noPickerMessage)
        }
    }

    val folderPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree(),
    ) { uri: Uri? ->
        if (uri != null) viewModel.importAppFolder(uri)
    }

    val installerPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        if (uri != null) viewModel.launchInstallerExe(uri)
    }

    val loaderPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        if (uri != null) viewModel.importLoaderFile(uri)
    }

    val tarballPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        if (uri != null) viewModel.importRootfsTarball(uri)
    }

    val wallpaperPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        if (uri != null) viewModel.importCustomWallpaper(uri)
    }

    val logExportPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("text/plain"),
    ) { uri: Uri? ->
        if (uri != null) viewModel.exportLogs(uri)
    }

    var pendingSaveFilePath by rememberSaveable { mutableStateOf<String?>(null) }
    val browserSavePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("*/*"),
    ) { uri: Uri? ->
        val srcPath = pendingSaveFilePath
        pendingSaveFilePath = null
        if (uri != null && !srcPath.isNullOrBlank()) {
            viewModel.exportFileToUri(File(srcPath), uri)
        }
    }

    val onSwitch32Bit: () -> Unit = {
        val path = session.installSummary.bundledInstallerPath
        if (path.isNotBlank()) viewModel.installFromLocalExe(path)
    }

    Scaffold(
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
        Box(modifier = Modifier.padding(innerPadding)) {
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
                    onSelectMode = viewModel::setLaunchMode,
                    onPickAppFolder = { safeLaunch(folderPicker, null) },
                    onPickInstallerExe = { safeLaunch(installerPicker, arrayOf("*/*")) },
                    onPickLoaderExe = { safeLaunch(loaderPicker, arrayOf("*/*")) },
                    onConvertTo32Bit = onSwitch32Bit,
                    onLaunch = { viewModel.launchSession(context) },
                    onOpenDisplay = { PrebuiltLorieX11Host.bringToForeground(context) },
                    onKill = viewModel::killSession,
                )
                1 -> SettingsScreen(
                    settings = settings,
                    session = session,
                    hasCustomWallpaper = hasCustomWallpaper,
                    updateState = updateState,
                    onCheckForUpdates = { viewModel.checkForUpdates(manual = true) },
                    onOpenUpdateUrl = ::openUrl,
                    onBootstrapRuntime = viewModel::bootstrapNonRootRuntime,
                    onSelectLocaleMode = viewModel::setLocaleMode,
                    onSelectGeometry = viewModel::setGeometryPreset,
                    onSelectWallpaperMode = { mode ->
                        if (mode == WallpaperMode.CUSTOM && !hasCustomWallpaper) {
                            safeLaunch(wallpaperPicker, arrayOf("image/*"))
                        } else {
                            viewModel.setWallpaperMode(mode)
                        }
                    },
                    onPickCustomWallpaper = { safeLaunch(wallpaperPicker, arrayOf("image/*")) },
                    onPickInstallerExe = { safeLaunch(installerPicker, arrayOf("*/*")) },
                    onPickLoaderExe = { safeLaunch(loaderPicker, arrayOf("*/*")) },
                    onPickAppFolder = { safeLaunch(folderPicker, null) },
                    onConvertTo32Bit = onSwitch32Bit,
                    onSelectDiagnosticPreset = viewModel::setDiagnosticPreset,
                    onToggleAllowNet = viewModel::setAllowNet,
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
                    onImportRootfsTarball = { safeLaunch(tarballPicker, arrayOf("*/*")) },
                )
                else -> DiagnosticsScreen(
                    logLines = logLines,
                    session = session,
                    sandboxRoot = remember { viewModel.filesSandboxRoot() },
                    resolveQuickFolder = viewModel::resolveQuickFolder,
                    onRunProbe = viewModel::runProbe,
                    onShareLog = viewModel::shareSessionLog,
                    onExportLog = { safeLaunch(logExportPicker, "vagwine-session-latest.log") },
                    onClearLog = viewModel::clearLogs,
                    onShareFile = viewModel::shareFile,
                    onSaveFile = { file ->
                        pendingSaveFilePath = file.absolutePath
                        safeLaunch(browserSavePicker, file.name)
                    },
                    onDeleteFile = viewModel::deleteReportFile,
                )
            }
        }
    }
}
