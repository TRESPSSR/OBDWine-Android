package io.github.trespssr.vagwine.ui

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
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

    var pendingSaveFile by remember { mutableStateOf<File?>(null) }
    val browserSavePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("*/*"),
    ) { uri: Uri? ->
        val src = pendingSaveFile
        pendingSaveFile = null
        if (uri != null && src != null) viewModel.exportFileToUri(src, uri)
    }

    val onSwitch32Bit: () -> Unit = {
        val path = session.installSummary.bundledInstallerPath
        if (path.isNotBlank()) viewModel.installFromLocalExe(path)
    }

    Scaffold(
        topBar = {
            TopAppBar(title = { Text(stringResource(R.string.app_name)) })
        },
        bottomBar = {
            NavigationBar {
                NavigationBarItem(
                    selected = tab == 0,
                    onClick = { tab = 0 },
                    icon = { Icon(Icons.Filled.PlayArrow, contentDescription = stringResource(R.string.nav_home)) },
                    label = { Text(stringResource(R.string.nav_home)) },
                )
                NavigationBarItem(
                    selected = tab == 1,
                    onClick = { tab = 1 },
                    icon = { Icon(Icons.Filled.Settings, contentDescription = stringResource(R.string.nav_settings)) },
                    label = { Text(stringResource(R.string.nav_settings)) },
                )
                NavigationBarItem(
                    selected = tab == 2,
                    onClick = { tab = 2 },
                    icon = { Icon(Icons.Filled.Build, contentDescription = stringResource(R.string.nav_logs)) },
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
                    onRefresh = viewModel::refreshEnvironment,
                    onGrantUsbPermission = viewModel::requestUsbPermissions,
                    onBootstrapRuntime = viewModel::bootstrapNonRootRuntime,
                    onSelectMode = viewModel::setLaunchMode,
                    onPickAppFolder = { folderPicker.launch(null) },
                    onPickInstallerExe = { installerPicker.launch(arrayOf("*/*")) },
                    onPickLoaderExe = { loaderPicker.launch(arrayOf("*/*")) },
                    onConvertTo32Bit = onSwitch32Bit,
                    onLaunch = { viewModel.launchSession(context) },
                    onOpenDisplay = { PrebuiltLorieX11Host.bringToForeground(context) },
                    onKill = viewModel::killSession,
                )
                1 -> SettingsScreen(
                    settings = settings,
                    session = session,
                    hasCustomWallpaper = viewModel.hasCustomWallpaper(),
                    onBootstrapRuntime = viewModel::bootstrapNonRootRuntime,
                    onSelectLocaleMode = viewModel::setLocaleMode,
                    onSelectGeometry = viewModel::setGeometryPreset,
                    onSelectWallpaperMode = { mode ->
                        if (mode == WallpaperMode.CUSTOM && !viewModel.hasCustomWallpaper()) {
                            wallpaperPicker.launch(arrayOf("image/*"))
                        } else {
                            viewModel.setWallpaperMode(mode)
                        }
                    },
                    onPickCustomWallpaper = { wallpaperPicker.launch(arrayOf("image/*")) },
                    onPickInstallerExe = { installerPicker.launch(arrayOf("*/*")) },
                    onPickLoaderExe = { loaderPicker.launch(arrayOf("*/*")) },
                    onPickAppFolder = { folderPicker.launch(null) },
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
                    onImportRootfsTarball = { tarballPicker.launch(arrayOf("*/*")) },
                )
                else -> DiagnosticsScreen(
                    logLines = logLines,
                    session = session,
                    sandboxRoot = remember { viewModel.filesSandboxRoot() },
                    resolveQuickFolder = viewModel::resolveQuickFolder,
                    onRunProbe = viewModel::runProbe,
                    onShareLog = viewModel::shareSessionLog,
                    onExportLog = { logExportPicker.launch("vagwine-session-latest.log") },
                    onClearLog = viewModel::clearLogs,
                    onShareFile = viewModel::shareFile,
                    onSaveFile = { file ->
                        pendingSaveFile = file
                        browserSavePicker.launch(file.name)
                    },
                    onDeleteFile = viewModel::deleteReportFile,
                )
            }
        }
    }
}
