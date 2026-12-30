package io.github.trespssr.vagwine.ui

import android.content.Context
import android.content.ContextWrapper
import android.os.PowerManager
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.trespssr.vagwine.BuildConfig
import io.github.trespssr.vagwine.R
import io.github.trespssr.vagwine.core.OemDeviceHints
import io.github.trespssr.vagwine.core.OemFamily
import io.github.trespssr.vagwine.core.UpdateCheckState
import io.github.trespssr.vagwine.core.WineMonoManager
import io.github.trespssr.vagwine.model.AppLocaleMode
import io.github.trespssr.vagwine.model.AppSettings
import io.github.trespssr.vagwine.model.DiagnosticPreset
import io.github.trespssr.vagwine.model.FtdiBridgeMode
import io.github.trespssr.vagwine.model.LaunchMode
import io.github.trespssr.vagwine.model.SessionState
import io.github.trespssr.vagwine.model.SessionStatus
import io.github.trespssr.vagwine.model.WallpaperMode
import java.io.File

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(
    settings: AppSettings,
    session: SessionState,
    hasCustomWallpaper: Boolean,
    updateState: UpdateCheckState,
    onCheckForUpdates: () -> Unit,
    onOpenUpdateUrl: (String) -> Unit,
    onBootstrapRuntime: () -> Unit,
    onSelectLocaleMode: (AppLocaleMode) -> Unit,
    onSelectGeometry: (String) -> Unit,
    onSelectWallpaperMode: (WallpaperMode) -> Unit,
    onPickCustomWallpaper: () -> Unit,
    onPickInstallerExe: () -> Unit,
    onPickExtraInstaller: () -> Unit,
    onPickLoaderExe: () -> Unit,
    onSelectTargetExe: (String) -> Unit,
    onSetLaunchArgs: (String) -> Unit,
    onConvertTo32Bit: () -> Unit,
    onCleanupCaches: () -> Unit,
    onResetAppFiles: () -> Unit,
    onInstallWineMono: () -> Unit,
    onRemoveWineMono: () -> Unit,
    onInstallJetMdac: () -> Unit,
    onRemoveJetMdac: () -> Unit,
    onInstallOpenMvciDriver: () -> Unit,
    onRemoveOpenMvciDriver: () -> Unit,
    onSelectDiagnosticPreset: (DiagnosticPreset) -> Unit,
    onSelectFtdiBridgeMode: (FtdiBridgeMode) -> Unit,
    onToggleBuiltInFilePicker: (Boolean) -> Unit,
    onToggleAllowNet: (Boolean) -> Unit,
    onToggleCheckUpdates: (Boolean) -> Unit,
    onRequestIgnoreBatteryOptimizations: () -> Unit,
    onImportRootfsTarball: () -> Unit,
    isOperationBusy: Boolean = false,
) {
    val context = LocalContext.current
    fun checkIgnoringBattery(): Boolean = context.getSystemService(PowerManager::class.java)
        ?.isIgnoringBatteryOptimizations(context.packageName) == true
    var ignoringBattery by remember { mutableStateOf(checkIgnoringBattery()) }
    val lifecycleOwner = remember(context) { context.findLifecycleOwner() }
    DisposableEffect(lifecycleOwner) {
        if (lifecycleOwner == null) return@DisposableEffect onDispose {}
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                ignoringBattery = checkIgnoringBattery()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    var showGuide by rememberSaveable { mutableStateOf(false) }
    var showAdvanced by rememberSaveable { mutableStateOf(false) }
    var showResetAppDialog by rememberSaveable { mutableStateOf(false) }
    val isLandscape = LocalConfiguration.current.screenWidthDp > LocalConfiguration.current.screenHeightDp
    val install = session.installSummary
    val runtimeReady = session.nonRootRuntimeReady
    val bootstrapping = session.bootstrapProgress != null
    val canEditFiles = runtimeReady && !session.isBusy && !bootstrapping && !isOperationBusy
    val needs32BitWarning = install.primaryExeIs64Bit &&
        (install.hasSerialHelper || install.hasHidHelper ||
            settings.launchMode == LaunchMode.SERIAL_HELPER || settings.launchMode == LaunchMode.HID_HELPER)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = if (isLandscape) 12.dp else 16.dp, vertical = if (isLandscape) 8.dp else 16.dp),
        verticalArrangement = Arrangement.spacedBy(if (isLandscape) 8.dp else 12.dp),
    ) {
        // Display, Wallpaper & Network
        Card(
            shape = MaterialTheme.shapes.large,
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = stringResource(R.string.settings_general_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )

                Text(stringResource(R.string.settings_screen_size), style = MaterialTheme.typography.bodyLarge)
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    AppSettings.GEOMETRY_PRESETS.forEach { preset ->
                        val label = when (preset) {
                            "" -> stringResource(R.string.settings_fullscreen)
                            else -> preset.replace("x", "×")
                        }
                        FilterChip(
                            selected = settings.geometryPreset == preset,
                            onClick = { onSelectGeometry(preset) },
                            label = { Text(label, maxLines = 1, softWrap = false) },
                        )
                    }
                }
                Text(
                    text = stringResource(R.string.settings_fullscreen_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                HorizontalDivider()

                Text(stringResource(R.string.settings_wallpaper_title), style = MaterialTheme.typography.bodyLarge)
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    WallpaperMode.entries.forEach { mode ->
                        FilterChip(
                            selected = settings.wallpaperMode == mode,
                            onClick = { onSelectWallpaperMode(mode) },
                            label = { Text(stringResource(mode.labelRes())) },
                        )
                    }
                }
                if (settings.wallpaperMode == WallpaperMode.CUSTOM) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = stringResource(
                                if (hasCustomWallpaper) R.string.settings_wallpaper_custom_saved else R.string.settings_wallpaper_custom_none,
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f).padding(end = 8.dp),
                        )
                        OutlinedButton(onClick = onPickCustomWallpaper) {
                            Text(stringResource(R.string.settings_wallpaper_choose), maxLines = 1, softWrap = false)
                        }
                    }
                }

                HorizontalDivider()

                SettingSwitchRow(
                    title = stringResource(R.string.settings_allow_net_title),
                    subtitle = stringResource(R.string.settings_allow_net_desc),
                    checked = settings.allowNet,
                    onCheckedChange = onToggleAllowNet,
                )
            }
        }

        // Quick guide
        Card(
            shape = MaterialTheme.shapes.large,
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.primaryContainer,
                contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
            ),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { showGuide = !showGuide },
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Info,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                    )
                    Text(
                        text = stringResource(R.string.guide_title),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.weight(1f),
                    )
                    Icon(
                        imageVector = if (showGuide) Icons.Filled.KeyboardArrowUp else Icons.Filled.KeyboardArrowDown,
                        contentDescription = stringResource(
                            if (showGuide) R.string.action_collapse else R.string.action_expand,
                        ),
                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                }
                if (showGuide) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.16f))
                    Text(text = stringResource(R.string.guide_step1), style = MaterialTheme.typography.bodySmall)
                    Text(text = stringResource(R.string.guide_step2), style = MaterialTheme.typography.bodySmall)
                    Text(text = stringResource(R.string.guide_step3), style = MaterialTheme.typography.bodySmall)
                    Text(text = stringResource(R.string.guide_step4), style = MaterialTheme.typography.bodySmall)
                    Text(text = stringResource(R.string.guide_step5), style = MaterialTheme.typography.bodySmall)
                    Text(
                        text = stringResource(R.string.guide_safety_note),
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                }
            }
        }

        // Diagnostic software
        Card(
            shape = MaterialTheme.shapes.large,
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = stringResource(R.string.settings_diagnostic_software_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )

                val archTag = stringResource(
                    if (install.primaryExeIs64Bit) R.string.step2_arch_64 else R.string.step2_arch_32,
                )
                val swSummary = if (install.hasAnyExecutable) {
                    val parts = buildList {
                        if (install.hasPrimaryExe) {
                            add(
                                if (install.primaryExeName.isNotBlank()) {
                                    "${install.primaryExeName} ($archTag)"
                                } else {
                                    stringResource(R.string.step2_bin_primary_exe, archTag)
                                },
                            )
                        }
                        if (install.hasBackupExe) add(stringResource(R.string.step2_bin_backup_exe, archTag))
                        if (install.hasSerialHelper) add(stringResource(R.string.step2_bin_serial_helper))
                        if (install.hasHidHelper) add(stringResource(R.string.step2_bin_hid_helper))
                    }.joinToString(" • ")
                    stringResource(R.string.step2_installed_summary, parts)
                } else {
                    stringResource(R.string.step2_empty_hint)
                }
                Text(
                    text = swSummary,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                if (session.status == SessionStatus.ERROR && session.statusMessage.isNotBlank()) {
                    Text(
                        text = session.statusMessage,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }

                val selectableExes = (
                    install.installedExePaths + listOfNotNull(install.primaryExePath.takeIf { it.isNotBlank() })
                    ).distinct()
                if (selectableExes.size > 1) {
                    val nameCounts = selectableExes.groupingBy { File(it).name.lowercase() }.eachCount()
                    Text(
                        text = stringResource(R.string.settings_active_exe_title),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        selectableExes.forEach { exePath ->
                            val exeFile = File(exePath)
                            val label = if ((nameCounts[exeFile.name.lowercase()] ?: 0) > 1 && exeFile.parentFile != null) {
                                "${exeFile.parentFile!!.name}/${exeFile.name}"
                            } else {
                                exeFile.name
                            }
                            FilterChip(
                                selected = exePath == install.primaryExePath,
                                onClick = { onSelectTargetExe(exePath) },
                                enabled = canEditFiles,
                                label = { Text(label, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                            )
                        }
                    }
                }

                if (install.hasAnyExecutable) {
                    OutlinedTextField(
                        value = settings.customLaunchArgs,
                        onValueChange = onSetLaunchArgs,
                        enabled = canEditFiles,
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text(stringResource(R.string.settings_launch_args_label)) },
                        placeholder = { Text(stringResource(R.string.settings_launch_args_placeholder)) },
                        supportingText = { Text(stringResource(R.string.settings_launch_args_hint)) },
                        keyboardOptions = KeyboardOptions(
                            autoCorrectEnabled = false,
                            imeAction = ImeAction.Done,
                        ),
                        trailingIcon = if (settings.customLaunchArgs.isNotEmpty() && canEditFiles) {
                            {
                                IconButton(onClick = { onSetLaunchArgs("") }) {
                                    Icon(
                                        imageVector = Icons.Default.Close,
                                        contentDescription = stringResource(R.string.settings_launch_args_clear),
                                    )
                                }
                            }
                        } else {
                            null
                        },
                    )
                }

                if (needs32BitWarning && install.bundledInstallerPath.isNotBlank()) {
                    Button(
                        onClick = onConvertTo32Bit,
                        enabled = canEditFiles,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(stringResource(R.string.step2_switch_32bit))
                    }
                }

                Button(
                    onClick = onPickInstallerExe,
                    enabled = canEditFiles,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.step2_install_exe))
                }
                OutlinedButton(
                    onClick = onPickExtraInstaller,
                    enabled = canEditFiles,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.settings_run_extra_installer))
                }
                OutlinedButton(
                    onClick = onPickLoaderExe,
                    enabled = canEditFiles,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.step2_add_helper_optional))
                }

                OutlinedButton(
                    onClick = { showResetAppDialog = true },
                    enabled = canEditFiles && install.hasAnyExecutable,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.settings_reset_app_files))
                }

                HorizontalDivider()

                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(stringResource(R.string.settings_app_language), style = MaterialTheme.typography.bodyLarge)
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        AppLocaleMode.entries.forEach { mode ->
                            FilterChip(
                                selected = settings.localeMode == mode,
                                enabled = !session.isBusy && !isOperationBusy,
                                onClick = { onSelectLocaleMode(mode) },
                                label = { Text(stringResource(mode.labelRes()), maxLines = 1, softWrap = false) },
                            )
                        }
                    }
                    Text(
                        text = stringResource(settings.localeMode.descriptionRes()),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

            }
        }

        // USB & Cable
        Card(
            shape = MaterialTheme.shapes.large,
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = stringResource(R.string.settings_usb_cable_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = stringResource(R.string.settings_ftdi_guide),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(stringResource(R.string.settings_ftdi_mode_title), style = MaterialTheme.typography.bodyLarge)
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        FtdiBridgeMode.entries.forEach { mode ->
                            FilterChip(
                                selected = settings.ftdiBridgeMode == mode,
                                enabled = !session.isBusy && !isOperationBusy,
                                onClick = { onSelectFtdiBridgeMode(mode) },
                                label = { Text(stringResource(mode.labelRes()), maxLines = 1, softWrap = false) },
                            )
                        }
                    }
                    Text(
                        text = stringResource(settings.ftdiBridgeMode.descriptionRes()),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        // Wine environment
        Card(
            shape = MaterialTheme.shapes.large,
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = stringResource(R.string.settings_wine_environment_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )

                val activeBackendName = stringResource(R.string.backend_bionic_label)
                Text(
                    text = stringResource(
                        if (runtimeReady) R.string.settings_runtime_ready else R.string.settings_runtime_missing,
                        activeBackendName,
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                session.bootstrapProgress?.let { prog ->
                    Text(
                        text = prog,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                Button(
                    onClick = onBootstrapRuntime,
                    enabled = !session.isBusy && !bootstrapping && !isOperationBusy,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = stringResource(
                            if (runtimeReady) R.string.settings_runtime_repair else R.string.settings_runtime_install,
                        ),
                    )
                }
                OutlinedButton(
                    onClick = onImportRootfsTarball,
                    enabled = !session.isBusy && !bootstrapping && !isOperationBusy,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.settings_runtime_import))
                }

                if (session.storageBytes > 0L) {
                    val mb = (session.storageBytes / (1024 * 1024)).coerceAtLeast(1)
                    Text(
                        text = stringResource(R.string.settings_storage_used, mb),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                OutlinedButton(
                    onClick = onCleanupCaches,
                    enabled = !session.isBusy && !bootstrapping && !isOperationBusy,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.settings_clean_caches))
                }

                HorizontalDivider()

                Text(
                    text = stringResource(R.string.settings_mono_title),
                    style = MaterialTheme.typography.bodyLarge,
                )
                Text(
                    text = if (install.hasWineMono) {
                        stringResource(R.string.settings_mono_installed, WineMonoManager.MONO_VERSION)
                    } else {
                        stringResource(R.string.settings_mono_desc)
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedButton(
                    onClick = if (install.hasWineMono) onRemoveWineMono else onInstallWineMono,
                    enabled = !session.isBusy && !bootstrapping && !isOperationBusy && (install.hasWineMono || runtimeReady),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = stringResource(
                            if (install.hasWineMono) R.string.settings_mono_remove else R.string.settings_mono_install,
                        ),
                    )
                }

                HorizontalDivider()

                Text(
                    text = stringResource(R.string.settings_jet_mdac_title),
                    style = MaterialTheme.typography.bodyLarge,
                )
                Text(
                    text = stringResource(
                        if (install.hasJetMdac) R.string.settings_jet_mdac_installed else R.string.settings_jet_mdac_desc,
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedButton(
                    onClick = if (install.hasJetMdac) onRemoveJetMdac else onInstallJetMdac,
                    enabled = !session.isBusy && !bootstrapping && !isOperationBusy && (install.hasJetMdac || runtimeReady),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = stringResource(
                            if (install.hasJetMdac) R.string.settings_jet_mdac_remove else R.string.settings_jet_mdac_install,
                        ),
                    )
                }

                HorizontalDivider()

                Text(
                    text = stringResource(R.string.settings_mvci_title),
                    style = MaterialTheme.typography.bodyLarge,
                )
                Text(
                    text = stringResource(
                        if (install.hasOpenMvciDriver) R.string.settings_mvci_installed else R.string.settings_mvci_desc,
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedButton(
                    onClick = if (install.hasOpenMvciDriver) onRemoveOpenMvciDriver else onInstallOpenMvciDriver,
                    enabled = !session.isBusy && !bootstrapping && !isOperationBusy && (install.hasOpenMvciDriver || runtimeReady),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = stringResource(
                            if (install.hasOpenMvciDriver) R.string.settings_mvci_remove else R.string.settings_mvci_install,
                        ),
                    )
                }

            }
        }

        // Advanced & Troubleshooting (collapsed by default)
        Card(
            shape = MaterialTheme.shapes.large,
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { showAdvanced = !showAdvanced },
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                        Text(
                            text = stringResource(R.string.settings_advanced_title),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = stringResource(R.string.settings_advanced_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Icon(
                        imageVector = if (showAdvanced) Icons.Filled.KeyboardArrowUp else Icons.Filled.KeyboardArrowDown,
                        contentDescription = stringResource(
                            if (showAdvanced) R.string.action_collapse else R.string.action_expand,
                        ),
                    )
                }

                if (showAdvanced) {
                    HorizontalDivider()

                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(stringResource(R.string.settings_log_level), style = MaterialTheme.typography.bodyLarge)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            DiagnosticPreset.entries.forEach { preset ->
                                FilterChip(
                                    selected = settings.diagnosticPreset == preset,
                                    enabled = !session.isBusy && !isOperationBusy,
                                    onClick = { onSelectDiagnosticPreset(preset) },
                                    label = { Text(stringResource(preset.labelRes()), maxLines = 1, softWrap = false) },
                                )
                            }
                        }
                        Text(
                            text = stringResource(settings.diagnosticPreset.descriptionRes()),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }

                    HorizontalDivider()

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                            Text(
                                text = stringResource(R.string.settings_builtin_picker_title),
                                style = MaterialTheme.typography.bodyLarge,
                            )
                            Text(
                                text = stringResource(R.string.settings_builtin_picker_desc),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = settings.useBuiltInFilePicker,
                            onCheckedChange = onToggleBuiltInFilePicker,
                        )
                    }

                    HorizontalDivider()

                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(stringResource(R.string.settings_battery_title), style = MaterialTheme.typography.bodyLarge)
                        Text(
                            text = stringResource(
                                if (ignoringBattery) {
                                    R.string.settings_battery_ok
                                } else {
                                    R.string.settings_battery_needed
                                },
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        OutlinedButton(
                            onClick = onRequestIgnoreBatteryOptimizations,
                        ) {
                            Text(stringResource(R.string.settings_battery_action))
                        }
                        val oemFamily = OemDeviceHints.detect()
                        if (oemFamily == OemFamily.ONEPLUS_OPLUS) {
                            Text(
                                text = stringResource(R.string.oem_oneplus_otg_tip),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            OutlinedButton(
                                onClick = { OemDeviceHints.openOtgOrUsbSettings(context) },
                            ) {
                                Text(stringResource(R.string.settings_oem_otg_action))
                            }
                        } else if (oemFamily == OemFamily.XIAOMI || oemFamily == OemFamily.HUAWEI) {
                            Text(
                                text = stringResource(R.string.settings_oem_xiaomi_huawei_tip),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }

        InterfaceLanguageCard(canChange = !session.isBusy && !bootstrapping && !isOperationBusy)

        // App & Updates
        Card(
            shape = MaterialTheme.shapes.large,
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = stringResource(R.string.settings_updates_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = stringResource(R.string.settings_version_line, BuildConfig.VERSION_NAME),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                when (updateState) {
                    UpdateCheckState.Checking -> {
                        Text(
                            text = stringResource(R.string.settings_update_checking),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                    is UpdateCheckState.UpdateAvailable -> {
                        Text(
                            text = stringResource(R.string.update_available_title, updateState.info.latestVersion),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                            fontWeight = FontWeight.Medium,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = {
                                    onOpenUpdateUrl(
                                        updateState.info.apkDownloadUrl ?: updateState.info.releasePageUrl,
                                    )
                                },
                            ) {
                                Text(stringResource(R.string.update_action_download), maxLines = 1, softWrap = false)
                            }
                            TextButton(
                                onClick = { onOpenUpdateUrl(updateState.info.releasePageUrl) },
                            ) {
                                Text(stringResource(R.string.update_action_notes), maxLines = 1, softWrap = false)
                            }
                        }
                    }
                    is UpdateCheckState.UpToDate -> {
                        Text(
                            text = stringResource(R.string.settings_update_up_to_date),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    is UpdateCheckState.Failed -> {
                        Text(
                            text = stringResource(R.string.settings_update_failed, updateState.message),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    UpdateCheckState.Idle -> Unit
                }
                SettingSwitchRow(
                    title = stringResource(R.string.settings_auto_updates_title),
                    subtitle = stringResource(R.string.settings_auto_updates_desc),
                    checked = settings.checkUpdatesOnStartup,
                    onCheckedChange = onToggleCheckUpdates,
                )
                OutlinedButton(
                    onClick = onCheckForUpdates,
                    enabled = updateState != UpdateCheckState.Checking,
                ) {
                    Text(
                        text = stringResource(
                            if (updateState == UpdateCheckState.Checking) {
                                R.string.settings_update_checking
                            } else {
                                R.string.settings_update_check
                            },
                        ),
                    )
                }
            }
        }

        // Safety & Legal Notice
        Card(
            shape = MaterialTheme.shapes.large,
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = stringResource(R.string.settings_safety_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = stringResource(R.string.settings_safety_body),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }

    if (showResetAppDialog) {
        AlertDialog(
            onDismissRequest = { showResetAppDialog = false },
            title = { Text(stringResource(R.string.settings_reset_app_dialog_title)) },
            text = { Text(stringResource(R.string.settings_reset_app_dialog_body)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        showResetAppDialog = false
                        onResetAppFiles()
                    },
                ) {
                    Text(
                        text = stringResource(R.string.settings_reset_app_dialog_confirm),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { showResetAppDialog = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }
}

@Composable
private fun SettingSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(text = title, style = MaterialTheme.typography.bodyLarge)
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

private tailrec fun Context.findLifecycleOwner(): LifecycleOwner? = when (this) {
    is LifecycleOwner -> this
    is ContextWrapper -> baseContext.findLifecycleOwner()
    else -> null
}
