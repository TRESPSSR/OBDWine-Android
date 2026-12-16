package io.github.trespssr.vagwine.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.DesktopWindows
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
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.trespssr.vagwine.R

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VagWineApp(viewModel: VagWineViewModel = viewModel()) {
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

    val logExportPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("text/plain"),
    ) { uri: Uri? ->
        if (uri != null) viewModel.exportLogs(uri)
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
                    icon = { Icon(Icons.Filled.DesktopWindows, contentDescription = stringResource(R.string.nav_display)) },
                    label = { Text(stringResource(R.string.nav_display)) },
                )
                NavigationBarItem(
                    selected = tab == 2,
                    onClick = { tab = 2 },
                    icon = { Icon(Icons.Filled.Settings, contentDescription = stringResource(R.string.nav_settings)) },
                    label = { Text(stringResource(R.string.nav_settings)) },
                )
                NavigationBarItem(
                    selected = tab == 3,
                    onClick = { tab = 3 },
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
                    onConvertTo32Bit = {
                        val path = session.installSummary.bundledInstallerPath
                        if (path.isNotBlank()) viewModel.installFromLocalExe(path)
                    },
                    onLaunch = viewModel::launchSession,
                    onKill = viewModel::killSession,
                )
                1 -> DisplayScreen(
                    session = session,
                    onOpenTermuxX11 = viewModel::openTermuxX11Fallback,
                    onStopSession = viewModel::killSession,
                )
                2 -> SettingsScreen(
                    settings = settings,
                    session = session,
                    onBootstrapRuntime = viewModel::bootstrapNonRootRuntime,
                    onSelectLocaleMode = viewModel::setLocaleMode,
                    onSelectExecutionBackend = viewModel::setExecutionBackend,
                    onSelectCpuTranslator = viewModel::setCpuTranslator,
                    onSelectGeometry = viewModel::setGeometryPreset,
                    onToggleSafeDynarec = viewModel::setSafeDynarec,
                    onToggleInterpreter = viewModel::setInterpreter,
                    onSelectDiagnosticPreset = viewModel::setDiagnosticPreset,
                    onToggleAllowNet = viewModel::setAllowNet,
                    onApplyShizukuFix = viewModel::applyShizukuPhantomFix,
                    onImportRootfsTarball = { tarballPicker.launch(arrayOf("*/*")) },
                    onSelectX11Preference = viewModel::setX11Preference,
                )
                else -> DiagnosticsScreen(
                    logLines = logLines,
                    session = session,
                    onRunProbe = viewModel::runProbe,
                    onShareLog = viewModel::shareSessionLog,
                    onExportLog = { logExportPicker.launch("vagwine-session-latest.log") },
                    onClearLog = viewModel::clearLogs,
                )
            }
        }
    }
}
