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
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.trespssr.vagwine.core.CableDetector
import io.github.trespssr.vagwine.model.AppSettings
import io.github.trespssr.vagwine.model.BannerSeverity
import io.github.trespssr.vagwine.model.CableInfo
import io.github.trespssr.vagwine.model.CableType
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
    val runtimeReady = if (settings.useRootBackend) {
        session.rootGranted == true && install.rootfsPresent
    } else {
        session.nonRootRuntimeReady
    }
    var showGuide by remember(install.hasAnyExecutable, install.primaryExeIs64Bit) {
        mutableStateOf(!install.hasAnyExecutable || install.primaryExeIs64Bit)
    }
    val hasFtdi = cables.any { it.cableType == CableType.FTDI_SERIAL } ||
        settings.launchMode == LaunchMode.SERIAL_HELPER ||
        effectiveMode == LaunchMode.SERIAL_HELPER
    val needsUsbPerm = cables.any { (it.deviceNode ?: "").contains("needs USB permission") }

    val statusHeader = when (session.status) {
        SessionStatus.IDLE -> if (runtimeReady) "Ready" else "Setup Needed"
        SessionStatus.STARTING -> "Starting..."
        SessionStatus.RUNNING -> "Running"
        SessionStatus.STOPPING -> "Stopping..."
        SessionStatus.ERROR -> "Attention Needed"
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // Status card
        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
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
                        Text("Refresh", maxLines = 1, softWrap = false)
                    }
                }
                if (session.statusMessage.isNotBlank() && session.statusMessage != statusHeader) {
                    Text(text = session.statusMessage, style = MaterialTheme.typography.bodyMedium)
                }
                val engineLabel = if (settings.useRootBackend) {
                    when (session.rootGranted) {
                        true -> "Runtime: Root ready"
                        false -> "Runtime: Root permission needed"
                        null -> "Runtime: Checking root..."
                    }
                } else {
                    if (session.nonRootRuntimeReady) "Runtime: Ready" else "Runtime: Not installed"
                }
                val screenLabel = when {
                    session.lorieLibraryAvailable -> "Display: Built-in"
                    session.termuxX11Installed -> "Display: Termux:X11"
                    else -> "Display: Install Termux:X11"
                }
                Text(
                    text = "$engineLabel  •  $screenLabel",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                session.bootstrapProgress?.let { prog ->
                    Text(
                        text = "Setting up: $prog",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                if (!settings.useRootBackend && !session.nonRootRuntimeReady) {
                    Button(
                        onClick = onBootstrapRuntime,
                        enabled = !session.isBusy && session.bootstrapProgress == null,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Install Runtime Engine", maxLines = 1, softWrap = false)
                    }
                }
            }
        }

        // Actionable warning/error banners (keep INFO details in Logs tab)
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

        // USB Cable card
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = "USB Cable",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                if (cables.isEmpty()) {
                    Text(
                        text = "No cable connected. Plug in your USB cable or pick a cable type below.",
                        style = MaterialTheme.typography.bodyMedium,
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
                        OutlinedButton(onClick = onGrantUsbPermission) {
                            Text("Allow USB Access", maxLines = 1, softWrap = false)
                        }
                    }
                }
                if (hasFtdi) {
                    Text(
                        text = "Tip: Plug the cable into your phone first, allow USB access, then plug it into the car.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                if (settings.launchMode == LaunchMode.AUTO && cables.isNotEmpty()) {
                    Text(
                        text = "Selected automatically: ${effectiveMode.title}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        // Cable type selector
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "Cable Type",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    LaunchMode.entries.forEach { mode ->
                        FilterChip(
                            selected = settings.launchMode == mode,
                            onClick = { onSelectMode(mode) },
                            label = { Text(mode.title, maxLines = 1, softWrap = false) },
                        )
                    }
                }
                Text(
                    text = settings.launchMode.subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        // Diagnostic Software card
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "Diagnostic Software",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                val archTag = if (install.primaryExeIs64Bit) "64-bit" else "32-bit"
                val summaryLine = if (!install.rootfsPresent) {
                    "Install the runtime engine above first, then install your Windows diagnostic app."
                } else if (!install.hasAnyExecutable) {
                    "No diagnostic binaries found yet. Select an installer .exe or import an existing folder."
                } else {
                    "Installed: " + buildList {
                        if (install.hasPrimaryExe) add("Main EXE ($archTag)")
                        if (install.hasBackupExe) add("Backup EXE ($archTag)")
                        if (install.hasSerialHelper) add("Serial Helper")
                        if (install.hasHidHelper) add("HID Helper")
                    }.joinToString(" • ")
                }
                Text(text = summaryLine, style = MaterialTheme.typography.bodyMedium)

                val needs32BitWarning = install.primaryExeIs64Bit &&
                    (install.hasSerialHelper || install.hasHidHelper || settings.launchMode != LaunchMode.DIRECT_EXE)
                if (needs32BitWarning) {
                    Text(
                        text = "64-bit target binary detected. Helper tools require the 32-bit x86 binary.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                    if (install.bundledInstallerPath.isNotBlank()) {
                        Button(
                            onClick = onConvertTo32Bit,
                            enabled = !session.isBusy && runtimeReady,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("Switch to 32-bit Binary")
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedButton(
                        onClick = onPickInstallerExe,
                        enabled = !session.isBusy && runtimeReady,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("Install App (.exe)", maxLines = 1, softWrap = false)
                    }
                    OutlinedButton(
                        onClick = onPickLoaderExe,
                        enabled = !session.isBusy && runtimeReady,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("Add Helper (.exe)", maxLines = 1, softWrap = false)
                    }
                }
                OutlinedButton(
                    onClick = onPickAppFolder,
                    enabled = !session.isBusy,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("Or Import Existing App Folder", maxLines = 1, softWrap = false)
                }
            }
        }

        // Plain-English collapsible installation guide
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
                        text = "How to Install",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Icon(
                        imageVector = if (showGuide) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                        contentDescription = if (showGuide) "Hide instructions" else "Show instructions",
                    )
                }
                if (showGuide) {
                    Text(
                        text = "1. Install the Wine/Box64 runtime engine above (one-time download).",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Text(
                        text = "2. Tap Install App (.exe) and pick your Windows installer file. Supported NSIS packages extract the 32-bit binary automatically.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Text(
                        text = "3. Using an adapter that needs a helper executable? Tap Add Helper (.exe) and select it.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Text(
                        text = "4. Plug USB into your phone first, allow USB access, then plug into the vehicle and tap Launch.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(4.dp))

        Button(
            onClick = onLaunch,
            enabled = !session.isBusy && runtimeReady,
            modifier = Modifier
                .fillMaxWidth()
                .height(52.dp),
        ) {
            Text(
                text = if (session.isBusy) "Running..." else "Launch",
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1,
                softWrap = false,
            )
        }

        OutlinedButton(
            onClick = onKill,
            colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
            modifier = Modifier
                .fillMaxWidth()
                .height(46.dp),
        ) {
            Text("Stop Session", maxLines = 1, softWrap = false)
        }
    }
}
