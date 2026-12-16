package io.github.trespssr.vagwine.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.trespssr.vagwine.R
import io.github.trespssr.vagwine.core.CableDetector
import io.github.trespssr.vagwine.model.AppSettings
import io.github.trespssr.vagwine.model.BannerSeverity
import io.github.trespssr.vagwine.model.CableInfo
import io.github.trespssr.vagwine.model.CableType
import io.github.trespssr.vagwine.model.ExecutionBackend
import io.github.trespssr.vagwine.model.LaunchMode
import io.github.trespssr.vagwine.model.SessionState
import io.github.trespssr.vagwine.model.SessionStatus

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun LauncherScreen(
    settings: AppSettings,
    cables: List<CableInfo>,
    session: SessionState,
    onRefresh: () -> Unit,
    onGrantUsbPermission: () -> Unit,
    onBootstrapRuntime: () -> Unit,
    onSelectMode: (LaunchMode) -> Unit,
    onPickAppFolder: () -> Unit,
    onPickInstallerExe: () -> Unit,
    onPickLoaderExe: () -> Unit,
    onConvertTo32Bit: () -> Unit,
    onLaunch: () -> Unit,
    onKill: () -> Unit,
) {
    val effectiveMode = CableDetector.resolveEffectiveMode(settings.launchMode, cables)
    val install = session.installSummary
    val runtimeReady = session.nonRootRuntimeReady
    val bootstrapping = session.bootstrapProgress != null
    val canEditFiles = runtimeReady && !session.isBusy && !bootstrapping
    val canLaunch = runtimeReady && install.hasAnyExecutable && !session.isBusy && !bootstrapping
    var showGuide by remember(runtimeReady, install.hasAnyExecutable, install.primaryExeIs64Bit) {
        mutableStateOf(!runtimeReady || !install.hasAnyExecutable || install.primaryExeIs64Bit)
    }
    val hasFtdi = cables.any { it.cableType == CableType.FTDI_SERIAL } ||
        settings.launchMode == LaunchMode.SERIAL_HELPER ||
        effectiveMode == LaunchMode.SERIAL_HELPER
    val needsUsbPerm = cables.any { (it.deviceNode ?: "").contains("needs USB permission") }

    val statusHeader = when (session.status) {
        SessionStatus.IDLE -> if (runtimeReady && install.hasAnyExecutable) {
            stringResource(R.string.status_ready)
        } else {
            stringResource(R.string.status_setup_needed)
        }
        SessionStatus.STARTING -> stringResource(R.string.status_starting)
        SessionStatus.RUNNING -> stringResource(R.string.status_running)
        SessionStatus.STOPPING -> stringResource(R.string.status_stopping)
        SessionStatus.ERROR -> stringResource(R.string.status_attention_needed)
    }

    val engineName = stringResource(settings.executionBackend.labelRes())
    val engineStateText = stringResource(
        if (runtimeReady) R.string.status_engine_state_ready else R.string.status_engine_state_missing,
    )
    val engineLine = stringResource(R.string.status_engine_line, engineName, engineStateText)
    val displayLine = when {
        session.lorieLibraryAvailable -> stringResource(R.string.status_display_builtin)
        session.termuxX11Installed -> stringResource(R.string.status_display_termux_x11)
        else -> stringResource(R.string.status_display_missing)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // Overview status card
        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = statusHeader,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    OutlinedButton(
                        onClick = onRefresh,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    ) {
                        Text(stringResource(R.string.action_refresh), maxLines = 1, softWrap = false)
                    }
                }
                if (session.status == SessionStatus.ERROR && session.statusMessage.isNotBlank()) {
                    Text(
                        text = session.statusMessage,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                Text(
                    text = "$engineLine  •  $displayLine",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (!session.lorieLibraryAvailable && !session.termuxX11Installed) {
                    Text(
                        text = stringResource(R.string.step1_termux_x11_missing),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        }

        // Actionable warning/error banners
        session.diagnosticBanners
            .filter { it.severity != BannerSeverity.INFO }
            .forEach { banner ->
                val containerColor = when (banner.severity) {
                    BannerSeverity.ERROR -> MaterialTheme.colorScheme.errorContainer
                    BannerSeverity.WARNING -> MaterialTheme.colorScheme.tertiaryContainer
                    BannerSeverity.INFO -> MaterialTheme.colorScheme.secondaryContainer
                }
                Card(
                    colors = CardDefaults.cardColors(containerColor = containerColor),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = banner.title,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(text = banner.detail, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }

        // Step 1: Runtime Engine
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                StepHeader(
                    title = stringResource(R.string.step1_title),
                    badgeText = stringResource(if (runtimeReady) R.string.badge_done else R.string.badge_required),
                    completed = runtimeReady,
                )
                Text(
                    text = stringResource(
                        if (settings.executionBackend == ExecutionBackend.BIONIC_ARM64EC) {
                            R.string.step1_desc_bionic
                        } else {
                            R.string.step1_desc_legacy
                        },
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                session.bootstrapProgress?.let { prog ->
                    Text(
                        text = stringResource(R.string.status_setting_up, prog),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                if (runtimeReady) {
                    Text(
                        text = stringResource(R.string.step1_ready_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                } else {
                    Button(
                        onClick = onBootstrapRuntime,
                        enabled = !session.isBusy && !bootstrapping,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = stringResource(
                                if (bootstrapping) R.string.step1_action_installing else R.string.step1_action_install,
                            ),
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                }
            }
        }

        // Step 2: Diagnostic Software
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val step2Badge = when {
                    !runtimeReady -> stringResource(R.string.badge_locked)
                    install.hasAnyExecutable -> stringResource(R.string.badge_done)
                    else -> stringResource(R.string.badge_required)
                }
                StepHeader(
                    title = stringResource(R.string.step2_title),
                    badgeText = step2Badge,
                    completed = runtimeReady && install.hasAnyExecutable,
                    locked = !runtimeReady,
                )

                val archTag = stringResource(
                    if (install.primaryExeIs64Bit) R.string.step2_arch_64 else R.string.step2_arch_32,
                )
                val summaryLine = when {
                    !runtimeReady -> stringResource(R.string.step2_locked_hint)
                    !install.hasAnyExecutable -> stringResource(R.string.step2_empty_hint)
                    else -> {
                        val parts = buildList {
                            if (install.hasPrimaryExe) add(stringResource(R.string.step2_bin_primary_exe, archTag))
                            if (install.hasBackupExe) add(stringResource(R.string.step2_bin_backup_exe, archTag))
                            if (install.hasSerialHelper) add(stringResource(R.string.step2_bin_serial_helper))
                            if (install.hasHidHelper) add(stringResource(R.string.step2_bin_hid_helper))
                        }.joinToString(" • ")
                        stringResource(R.string.step2_installed_summary, parts)
                    }
                }
                Text(
                    text = summaryLine,
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (runtimeReady) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                )

                val needs32BitWarning = install.primaryExeIs64Bit &&
                    (install.hasSerialHelper || install.hasHidHelper || settings.launchMode != LaunchMode.DIRECT_EXE)
                if (needs32BitWarning) {
                    Text(
                        text = stringResource(R.string.step2_64bit_warning),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                    if (install.bundledInstallerPath.isNotBlank()) {
                        Button(
                            onClick = onConvertTo32Bit,
                            enabled = canEditFiles,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(stringResource(R.string.step2_switch_32bit), maxLines = 1, softWrap = false)
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedButton(
                        onClick = onPickInstallerExe,
                        enabled = canEditFiles,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(stringResource(R.string.step2_install_exe), maxLines = 1, softWrap = false)
                    }
                    OutlinedButton(
                        onClick = onPickLoaderExe,
                        enabled = canEditFiles,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(stringResource(R.string.step2_add_helper), maxLines = 1, softWrap = false)
                    }
                }
                OutlinedButton(
                    onClick = onPickAppFolder,
                    enabled = canEditFiles,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.step2_import_folder), maxLines = 1, softWrap = false)
                }
            }
        }

        // Step 3: USB Cable & Mode
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val cableBadge = when {
                    cables.isNotEmpty() && !needsUsbPerm -> stringResource(R.string.badge_connected)
                    else -> stringResource(R.string.badge_optional)
                }
                StepHeader(
                    title = stringResource(R.string.step3_title),
                    badgeText = cableBadge,
                    completed = cables.isNotEmpty() && !needsUsbPerm,
                )

                if (cables.isEmpty()) {
                    Text(
                        text = stringResource(R.string.step3_no_cable),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    cables.forEach { cable ->
                        AssistChip(
                            onClick = onGrantUsbPermission,
                            label = {
                                Text(
                                    text = "${cable.productName} (${cable.vidPidHex})",
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            },
                        )
                    }
                    if (needsUsbPerm) {
                        Button(
                            onClick = onGrantUsbPermission,
                            enabled = !session.isBusy,
                        ) {
                            Text(stringResource(R.string.step3_allow_usb), maxLines = 1, softWrap = false)
                        }
                    }
                }
                if (hasFtdi) {
                    Text(
                        text = stringResource(R.string.step3_ftdi_plug_order),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                if (settings.launchMode == LaunchMode.AUTO && cables.isNotEmpty()) {
                    Text(
                        text = stringResource(
                            R.string.step3_auto_selected,
                            stringResource(effectiveMode.titleRes()),
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                Text(
                    text = stringResource(R.string.step3_mode_title),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Medium,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    LaunchMode.entries.forEach { mode ->
                        FilterChip(
                            selected = settings.launchMode == mode,
                            onClick = { onSelectMode(mode) },
                            label = { Text(stringResource(mode.titleRes()), maxLines = 1, softWrap = false) },
                        )
                    }
                }
                Text(
                    text = stringResource(settings.launchMode.subtitleRes()),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        // Step 4: Launch & Stop
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                StepHeader(
                    title = stringResource(R.string.step4_title),
                    badgeText = stringResource(
                        when {
                            !runtimeReady || !install.hasAnyExecutable -> R.string.badge_locked
                            else -> R.string.badge_ready
                        },
                    ),
                    completed = canLaunch,
                    locked = !runtimeReady || !install.hasAnyExecutable,
                )

                Button(
                    onClick = onLaunch,
                    enabled = canLaunch,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(52.dp),
                ) {
                    Text(
                        text = stringResource(if (session.isBusy) R.string.step4_running else R.string.step4_launch),
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        softWrap = false,
                    )
                }

                if (!canLaunch) {
                    val reasonText = when {
                        !runtimeReady -> stringResource(R.string.step4_req_runtime)
                        !install.hasAnyExecutable -> stringResource(R.string.step4_req_software)
                        else -> stringResource(R.string.step4_req_busy)
                    }
                    Text(
                        text = reasonText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                OutlinedButton(
                    onClick = onKill,
                    enabled = session.isBusy,
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(46.dp),
                ) {
                    Text(stringResource(R.string.step4_stop), maxLines = 1, softWrap = false)
                }
            }
        }

        // Collapsible localized step-by-step guide
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { showGuide = !showGuide },
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = stringResource(R.string.guide_title),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Icon(
                        imageVector = if (showGuide) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                        contentDescription = stringResource(
                            if (showGuide) R.string.action_collapse else R.string.action_expand,
                        ),
                    )
                }
                if (showGuide) {
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(text = stringResource(R.string.guide_step1), style = MaterialTheme.typography.bodySmall)
                    Text(text = stringResource(R.string.guide_step2), style = MaterialTheme.typography.bodySmall)
                    Text(text = stringResource(R.string.guide_step3), style = MaterialTheme.typography.bodySmall)
                    Text(text = stringResource(R.string.guide_step4), style = MaterialTheme.typography.bodySmall)
                    Text(text = stringResource(R.string.guide_step5), style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}

@Composable
private fun StepHeader(
    title: String,
    badgeText: String,
    completed: Boolean,
    locked: Boolean = false,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
        )
        val containerColor: Color = when {
            completed -> MaterialTheme.colorScheme.primaryContainer
            locked -> MaterialTheme.colorScheme.surfaceVariant
            else -> MaterialTheme.colorScheme.secondaryContainer
        }
        val contentColor: Color = when {
            completed -> MaterialTheme.colorScheme.onPrimaryContainer
            locked -> MaterialTheme.colorScheme.onSurfaceVariant
            else -> MaterialTheme.colorScheme.onSecondaryContainer
        }
        Surface(
            color = containerColor,
            contentColor = contentColor,
            shape = MaterialTheme.shapes.small,
        ) {
            Text(
                text = badgeText,
                style = MaterialTheme.typography.labelSmall,
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}
