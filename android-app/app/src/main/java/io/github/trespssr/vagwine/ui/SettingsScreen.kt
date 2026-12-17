package io.github.trespssr.vagwine.ui

import android.os.PowerManager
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
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.trespssr.vagwine.R
import io.github.trespssr.vagwine.model.AppLocaleMode
import io.github.trespssr.vagwine.model.AppSettings
import io.github.trespssr.vagwine.model.CpuTranslator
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
    onSelectLocaleMode: (AppLocaleMode) -> Unit,
    onSelectExecutionBackend: (ExecutionBackend) -> Unit,
    onSelectCpuTranslator: (CpuTranslator) -> Unit,
    onSelectGeometry: (String) -> Unit,
    onToggleSafeDynarec: (Boolean) -> Unit,
    onToggleInterpreter: (Boolean) -> Unit,
    onSelectDiagnosticPreset: (DiagnosticPreset) -> Unit,
    onToggleAllowNet: (Boolean) -> Unit,
    onApplyShizukuFix: () -> Unit,
    onRequestIgnoreBatteryOptimizations: () -> Unit,
    onImportRootfsTarball: () -> Unit,
    onSelectX11Preference: (X11Preference) -> Unit,
) {
    val context = LocalContext.current
    val ignoringBattery = context.getSystemService(PowerManager::class.java)
        ?.isIgnoringBatteryOptimizations(context.packageName) == true
    var showAdvanced by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // General settings
        Card(modifier = Modifier.fillMaxWidth()) {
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

                HorizontalDivider()

                Text(stringResource(R.string.settings_app_language), style = MaterialTheme.typography.bodyLarge)
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    AppLocaleMode.entries.forEach { mode ->
                        FilterChip(
                            selected = settings.localeMode == mode,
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

                HorizontalDivider()

                SettingSwitchRow(
                    title = stringResource(R.string.settings_allow_net_title),
                    subtitle = stringResource(R.string.settings_allow_net_desc),
                    checked = settings.allowNet,
                    onCheckedChange = onToggleAllowNet,
                )
            }
        }

        // Runtime installer / archive import
        val activeEngineReady = session.nonRootRuntimeReady
        val activeBackendName = stringResource(settings.executionBackend.labelRes())
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = stringResource(R.string.settings_runtime_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = stringResource(
                        if (activeEngineReady) R.string.settings_runtime_ready else R.string.settings_runtime_missing,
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
                            text = stringResource(
                                if (activeEngineReady) R.string.settings_runtime_repair else R.string.settings_runtime_install,
                            ),
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                    OutlinedButton(
                        onClick = onImportRootfsTarball,
                        enabled = !session.isBusy && session.bootstrapProgress == null,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(stringResource(R.string.settings_runtime_import), maxLines = 1, softWrap = false)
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
                        imageVector = if (showAdvanced) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                        contentDescription = stringResource(
                            if (showAdvanced) R.string.action_collapse else R.string.action_expand,
                        ),
                    )
                }

                if (showAdvanced) {
                    HorizontalDivider()

                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(stringResource(R.string.settings_engine_mode), style = MaterialTheme.typography.bodyLarge)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            ExecutionBackend.entries.forEach { backend ->
                                FilterChip(
                                    selected = settings.executionBackend == backend,
                                    onClick = { onSelectExecutionBackend(backend) },
                                    enabled = !session.isBusy,
                                    label = { Text(stringResource(backend.labelRes()), maxLines = 1, softWrap = false) },
                                )
                            }
                        }
                        Text(
                            text = stringResource(settings.executionBackend.descriptionRes()),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }

                    if (settings.executionBackend == ExecutionBackend.BIONIC_ARM64EC) {
                        HorizontalDivider()
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(stringResource(R.string.settings_cpu_translator), style = MaterialTheme.typography.bodyLarge)
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                CpuTranslator.entries.forEach { translator ->
                                    FilterChip(
                                        selected = settings.cpuTranslator == translator,
                                        onClick = { onSelectCpuTranslator(translator) },
                                        enabled = !session.isBusy,
                                        label = {
                                            Text(
                                                text = stringResource(translator.labelRes()),
                                                maxLines = 1,
                                                softWrap = false,
                                            )
                                        },
                                    )
                                }
                            }
                            Text(
                                text = stringResource(settings.cpuTranslator.descriptionRes()),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }

                    HorizontalDivider()

                    SettingSwitchRow(
                        title = stringResource(R.string.settings_safe_dynarec_title),
                        subtitle = stringResource(R.string.settings_safe_dynarec_desc),
                        checked = settings.safeDynarec,
                        onCheckedChange = onToggleSafeDynarec,
                    )
                    SettingSwitchRow(
                        title = stringResource(R.string.settings_interpreter_title),
                        subtitle = stringResource(R.string.settings_interpreter_desc),
                        checked = settings.interpreter,
                        onCheckedChange = onToggleInterpreter,
                    )

                    HorizontalDivider()

                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(stringResource(R.string.settings_log_level), style = MaterialTheme.typography.bodyLarge)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            DiagnosticPreset.entries.forEach { preset ->
                                FilterChip(
                                    selected = settings.diagnosticPreset == preset,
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

                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(stringResource(R.string.settings_screen_mode), style = MaterialTheme.typography.bodyLarge)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            X11Preference.entries.forEach { pref ->
                                FilterChip(
                                    selected = settings.x11Preference == pref,
                                    onClick = { onSelectX11Preference(pref) },
                                    label = { Text(stringResource(pref.labelRes()), maxLines = 1, softWrap = false) },
                                )
                            }
                        }
                        Text(
                            text = stringResource(
                                if (session.lorieLibraryAvailable) {
                                    R.string.settings_screen_lorie_ok
                                } else {
                                    R.string.settings_screen_termux_only
                                },
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }

                    HorizontalDivider()

                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(stringResource(R.string.settings_shizuku_title), style = MaterialTheme.typography.bodyLarge)
                        val shizukuSummary = stringResource(
                            when {
                                !session.shizukuStatus.installed -> R.string.settings_shizuku_not_installed
                                !session.shizukuStatus.binderAlive -> R.string.settings_shizuku_not_running
                                !session.shizukuStatus.permissionGranted -> R.string.settings_shizuku_needs_perm
                                else -> R.string.settings_shizuku_ready
                            },
                        )
                        Text(
                            text = shizukuSummary,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (session.shizukuStatus.lastResult.isNotBlank()) {
                            Text(text = session.shizukuStatus.lastResult, style = MaterialTheme.typography.bodySmall)
                        }
                        OutlinedButton(
                            onClick = onApplyShizukuFix,
                            enabled = session.shizukuStatus.installed && session.shizukuStatus.binderAlive,
                        ) {
                            Text(stringResource(R.string.settings_shizuku_apply), maxLines = 1, softWrap = false)
                        }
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
                            Text(stringResource(R.string.settings_battery_action), maxLines = 1, softWrap = false)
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
