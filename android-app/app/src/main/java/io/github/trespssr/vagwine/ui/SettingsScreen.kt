package io.github.trespssr.vagwine.ui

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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.trespssr.vagwine.model.AppSettings
import io.github.trespssr.vagwine.model.DiagnosticPreset
import io.github.trespssr.vagwine.model.ExecutionBackend
import io.github.trespssr.vagwine.model.SessionState
import io.github.trespssr.vagwine.model.X11Preference

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(
    settings: AppSettings,
    session: SessionState,
    onBootstrapRuntime: () -> Unit,
    onSelectExecutionBackend: (ExecutionBackend) -> Unit,
    onSelectGeometry: (String) -> Unit,
    onToggleSafeDynarec: (Boolean) -> Unit,
    onToggleInterpreter: (Boolean) -> Unit,
    onSelectDiagnosticPreset: (DiagnosticPreset) -> Unit,
    onToggleAllowNet: (Boolean) -> Unit,
    onApplyShizukuFix: () -> Unit,
    onSaveRootfsPath: (String) -> Unit,
    onImportRootfsTarball: () -> Unit,
    onSelectX11Preference: (X11Preference) -> Unit,
) {
    var rootfsDraft by remember(settings.rootfsPath) { mutableStateOf(settings.rootfsPath) }
    var showAdvanced by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // General everyday settings
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("General", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)

                Text("Screen Size", style = MaterialTheme.typography.bodyLarge)
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    AppSettings.GEOMETRY_PRESETS.forEach { preset ->
                        val label = when (preset) {
                            "" -> "Full Screen"
                            else -> preset.replace("x", "×")
                        }
                        FilterChip(
                            selected = settings.geometryPreset == preset,
                            onClick = { onSelectGeometry(preset) },
                            label = { Text(label, maxLines = 1, softWrap = false) },
                        )
                    }
                }

                HorizontalDivider()

                SettingSwitchRow(
                    title = "Allow Online Update Checks",
                    subtitle = "Disabled by default for offline use. Enable if your interface requires online updates.",
                    checked = settings.allowNet,
                    onCheckedChange = onToggleAllowNet,
                )
            }
        }

        // Wine / Box64 Runtime installer / backup
        val activeEngineReady = if (settings.useRootBackend) {
            session.rootGranted == true && session.installSummary.rootfsPresent
        } else {
            session.nonRootRuntimeReady
        }
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Wine / Box64 Runtime", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text(
                    text = when {
                        settings.useRootBackend && activeEngineReady ->
                            "Root chroot ready at ${settings.normalizedRootfsPath}. Tap Repair Engine to update XKB and USB shims."
                        settings.useRootBackend ->
                            "Root chroot missing or su not granted at ${settings.normalizedRootfsPath}."
                        activeEngineReady ->
                            "Installed and ready to launch Windows executables."
                        else ->
                            "Required before launching. Downloads the compatibility runtime (~250 MB)."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                session.bootstrapProgress?.let { prog ->
                    Text(text = prog, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Button(
                        onClick = onBootstrapRuntime,
                        enabled = !session.isBusy && session.bootstrapProgress == null,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(
                            text = if (activeEngineReady || settings.useRootBackend) "Repair Engine" else "Install Engine",
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                    OutlinedButton(
                        onClick = onImportRootfsTarball,
                        enabled = !session.isBusy,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("Import Backup", maxLines = 1, softWrap = false)
                    }
                }
            }
        }

        // Advanced & Troubleshooting (collapsed by default)
        Card(modifier = Modifier.fillMaxWidth()) {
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
                            text = "Advanced & Troubleshooting",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = "Compatibility modes, logs, and expert options",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Icon(
                        imageVector = if (showAdvanced) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                        contentDescription = if (showAdvanced) "Collapse" else "Expand",
                    )
                }

                if (showAdvanced) {
                    HorizontalDivider()

                    SettingSwitchRow(
                        title = "Compatibility Mode",
                        subtitle = "More stable for helper tools if startup freezes.",
                        checked = settings.safeDynarec,
                        onCheckedChange = onToggleSafeDynarec,
                    )
                    SettingSwitchRow(
                        title = "Slow Fallback Mode",
                        subtitle = "Much slower. Use only if Compatibility Mode still crashes.",
                        checked = settings.interpreter,
                        onCheckedChange = onToggleInterpreter,
                    )

                    HorizontalDivider()

                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("Log Detail Level", style = MaterialTheme.typography.bodyLarge)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            DiagnosticPreset.entries.forEach { preset ->
                                FilterChip(
                                    selected = settings.diagnosticPreset == preset,
                                    onClick = { onSelectDiagnosticPreset(preset) },
                                    label = { Text(preset.label, maxLines = 1, softWrap = false) },
                                )
                            }
                        }
                        val presetHelp = when (settings.diagnosticPreset) {
                            DiagnosticPreset.NORMAL -> "Standard error logging for everyday use."
                            DiagnosticPreset.LOADER_CRASH -> "Records extra startup details for troubleshooting crashes."
                            DiagnosticPreset.USB_HID_SERIAL -> "Records detailed USB cable traffic for troubleshooting connections."
                        }
                        Text(
                            text = presetHelp,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }

                    HorizontalDivider()

                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("Engine Mode", style = MaterialTheme.typography.bodyLarge)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            ExecutionBackend.entries.forEach { backend ->
                                FilterChip(
                                    selected = settings.executionBackend == backend,
                                    onClick = { onSelectExecutionBackend(backend) },
                                    label = { Text(backend.label, maxLines = 1, softWrap = false) },
                                )
                            }
                        }
                        Text(
                            text = settings.executionBackend.description,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }

                    HorizontalDivider()

                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("Screen Mode", style = MaterialTheme.typography.bodyLarge)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            X11Preference.entries.forEach { pref ->
                                FilterChip(
                                    selected = settings.x11Preference == pref,
                                    onClick = { onSelectX11Preference(pref) },
                                    label = { Text(pref.label, maxLines = 1, softWrap = false) },
                                )
                            }
                        }
                        Text(
                            text = if (session.lorieLibraryAvailable) "Built-in screen support available." else "Uses Termux:X11 to show the app window.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }

                    HorizontalDivider()

                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("Prevent Background Kills (Shizuku)", style = MaterialTheme.typography.bodyLarge)
                        val shizukuSummary = when {
                            !session.shizukuStatus.installed -> "Optional: install Shizuku if Android closes the runtime in the background."
                            !session.shizukuStatus.binderAlive -> "Shizuku is installed but not running. Start Shizuku via Wireless Debugging."
                            !session.shizukuStatus.permissionGranted -> "Shizuku is running. Tap below to grant permission and apply the fix."
                            else -> "Shizuku is ready."
                        }
                        Text(
                            text = shizukuSummary,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (session.shizukuStatus.lastResult.isNotBlank()) {
                            Text(text = session.shizukuStatus.lastResult, style = MaterialTheme.typography.bodySmall)
                        }
                        OutlinedButton(onClick = onApplyShizukuFix) {
                            Text("Apply Background Fix", maxLines = 1, softWrap = false)
                        }
                    }

                    if (settings.useRootBackend) {
                        HorizontalDivider()

                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text("Root Folder Path", style = MaterialTheme.typography.bodyLarge)
                            OutlinedTextField(
                                value = rootfsDraft,
                                onValueChange = { rootfsDraft = it },
                                label = { Text("Folder path") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            OutlinedButton(onClick = { onSaveRootfsPath(rootfsDraft) }) {
                                Text("Save Path", maxLines = 1, softWrap = false)
                            }
                        }
                    }
                }
            }
        }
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
