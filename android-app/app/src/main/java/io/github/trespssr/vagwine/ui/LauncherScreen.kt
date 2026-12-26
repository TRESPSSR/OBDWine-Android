package io.github.trespssr.vagwine.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.trespssr.vagwine.R
import io.github.trespssr.vagwine.core.CableDetector
import io.github.trespssr.vagwine.core.OemDeviceHints
import io.github.trespssr.vagwine.core.OemFamily
import io.github.trespssr.vagwine.core.UpdateCheckState
import io.github.trespssr.vagwine.model.AppLocaleMode
import io.github.trespssr.vagwine.model.AppSettings
import io.github.trespssr.vagwine.model.BannerSeverity
import io.github.trespssr.vagwine.model.CableInfo
import io.github.trespssr.vagwine.model.CableType
import io.github.trespssr.vagwine.model.LaunchMode
import io.github.trespssr.vagwine.model.SessionState
import io.github.trespssr.vagwine.model.SessionStatus

private enum class HealthTone {
    GOOD,
    WARN,
    NEUTRAL,
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun LauncherScreen(
    settings: AppSettings,
    cables: List<CableInfo>,
    session: SessionState,
    updateState: UpdateCheckState,
    dismissedUpdateTag: String,
    onOpenUpdateUrl: (String) -> Unit,
    onDismissUpdate: (String) -> Unit,
    onRefresh: () -> Unit,
    onGrantUsbPermission: () -> Unit,
    onBootstrapRuntime: () -> Unit,
    onInstallWineMono: () -> Unit,
    onSelectMode: (LaunchMode) -> Unit,
    onSelectLocaleMode: (AppLocaleMode) -> Unit,
    onPickInstallerExe: () -> Unit,
    onPickLoaderExe: () -> Unit,
    onConvertTo32Bit: () -> Unit,
    onLaunch: () -> Unit,
    onOpenDisplay: () -> Unit,
    onKill: () -> Unit,
    isOperationBusy: Boolean = false,
) {
    val effectiveMode = CableDetector.resolveEffectiveMode(settings.launchMode, cables)
    val install = session.installSummary
    val runtimeReady = session.nonRootRuntimeReady
    val isSetupComplete = runtimeReady && install.hasAnyExecutable
    val bootstrapping = session.bootstrapProgress != null
    val canEditFiles = runtimeReady && !session.isBusy && !bootstrapping && !isOperationBusy
    val canLaunch = isSetupComplete && !session.isBusy && !bootstrapping && !isOperationBusy
    val needsUsbPerm = cables.any { it.needsPermission }
    val hasFtdi = cables.any { it.cableType == CableType.FTDI_SERIAL } ||
        settings.launchMode == LaunchMode.SERIAL_HELPER ||
        effectiveMode == LaunchMode.SERIAL_HELPER

    val isLandscape = LocalConfiguration.current.screenWidthDp > LocalConfiguration.current.screenHeightDp
    val needs32BitWarning = install.primaryExeIs64Bit &&
        (install.hasSerialHelper || install.hasHidHelper ||
            effectiveMode == LaunchMode.SERIAL_HELPER || effectiveMode == LaunchMode.HID_HELPER)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = if (isLandscape) 12.dp else 16.dp, vertical = if (isLandscape) 8.dp else 16.dp),
        verticalArrangement = Arrangement.spacedBy(if (isLandscape) 8.dp else 12.dp),
    ) {
        // Update available banner
        val availableUpdate = (updateState as? UpdateCheckState.UpdateAvailable)
            ?.info
            ?.takeIf { it.tagName != dismissedUpdateTag }
        if (availableUpdate != null) {
            Card(
                shape = MaterialTheme.shapes.large,
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = stringResource(R.string.update_available_title, availableUpdate.latestVersion),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = stringResource(R.string.update_available_body),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Button(
                            onClick = {
                                onOpenUpdateUrl(availableUpdate.apkDownloadUrl ?: availableUpdate.releasePageUrl)
                            },
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
                        ) {
                            Text(stringResource(R.string.update_action_download), maxLines = 1, softWrap = false)
                        }
                        TextButton(
                            onClick = { onDismissUpdate(availableUpdate.tagName) },
                        ) {
                            Text(stringResource(R.string.update_action_later), maxLines = 1, softWrap = false)
                        }
                    }
                }
            }
        }

        // Actionable warning/error banners (both setup & daily views)
        session.diagnosticBanners
            .filter { it.severity != BannerSeverity.INFO }
            .forEach { banner ->
                val containerColor = when (banner.severity) {
                    BannerSeverity.ERROR -> MaterialTheme.colorScheme.errorContainer
                    BannerSeverity.WARNING -> MaterialTheme.colorScheme.tertiaryContainer
                    BannerSeverity.INFO -> MaterialTheme.colorScheme.secondaryContainer
                }
                Card(
                    shape = MaterialTheme.shapes.large,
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

        if (!isSetupComplete) {
            SetupWorkflowView(
                session = session,
                runtimeReady = runtimeReady,
                bootstrapping = bootstrapping,
                canEditFiles = canEditFiles,
                isOperationBusy = isOperationBusy,
                needs32BitWarning = needs32BitWarning,
                onRefresh = onRefresh,
                onBootstrapRuntime = onBootstrapRuntime,
                onPickInstallerExe = onPickInstallerExe,
                onPickLoaderExe = onPickLoaderExe,
                onConvertTo32Bit = onConvertTo32Bit,
            )
        } else {
            DailyDashboardView(
                settings = settings,
                cables = cables,
                session = session,
                effectiveMode = effectiveMode,
                canEditFiles = canEditFiles,
                isOperationBusy = isOperationBusy,
                needsUsbPerm = needsUsbPerm,
                hasFtdi = hasFtdi,
                needs32BitWarning = needs32BitWarning,
                canLaunch = canLaunch,
                onRefresh = onRefresh,
                onGrantUsbPermission = onGrantUsbPermission,
                onPickLoaderExe = onPickLoaderExe,
                onConvertTo32Bit = onConvertTo32Bit,
                onInstallWineMono = onInstallWineMono,
                onSelectMode = onSelectMode,
                onSelectLocaleMode = onSelectLocaleMode,
                onLaunch = onLaunch,
                onOpenDisplay = onOpenDisplay,
                onKill = onKill,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DailyDashboardView(
    settings: AppSettings,
    cables: List<CableInfo>,
    session: SessionState,
    effectiveMode: LaunchMode,
    canEditFiles: Boolean,
    isOperationBusy: Boolean,
    needsUsbPerm: Boolean,
    hasFtdi: Boolean,
    needs32BitWarning: Boolean,
    canLaunch: Boolean,
    onRefresh: () -> Unit,
    onGrantUsbPermission: () -> Unit,
    onPickLoaderExe: () -> Unit,
    onConvertTo32Bit: () -> Unit,
    onInstallWineMono: () -> Unit,
    onSelectMode: (LaunchMode) -> Unit,
    onSelectLocaleMode: (AppLocaleMode) -> Unit,
    onLaunch: () -> Unit,
    onOpenDisplay: () -> Unit,
    onKill: () -> Unit,
) {
    val install = session.installSummary
    val needsWineMono = install.primaryExeRequiresDotNet && !install.hasWineMono
    val missingHelper = CableDetector.detectMissingHelper(settings.launchMode, cables, install)
    val statusHeader = when (session.status) {
        SessionStatus.IDLE -> stringResource(R.string.status_ready)
        SessionStatus.STARTING -> stringResource(R.string.status_starting)
        SessionStatus.RUNNING -> stringResource(R.string.status_running)
        SessionStatus.STOPPING -> stringResource(R.string.status_stopping)
        SessionStatus.ERROR -> stringResource(R.string.status_attention_needed)
    }

    // Compact daily status overview card
    Card(
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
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
                IconButton(
                    onClick = onRefresh,
                    modifier = Modifier.size(34.dp),
                ) {
                    Icon(
                        imageVector = Icons.Filled.Refresh,
                        contentDescription = stringResource(R.string.action_refresh),
                    )
                }
            }

            if (session.status == SessionStatus.ERROR && session.statusMessage.isNotBlank()) {
                Text(
                    text = session.statusMessage,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

            StatusIndicatorRow(
                label = stringResource(R.string.home_status_runtime),
                value = stringResource(R.string.home_status_runtime_ok),
                tone = HealthTone.GOOD,
            )

            val archLabel = stringResource(
                if (install.primaryExeIs64Bit) R.string.step2_arch_64 else R.string.step2_arch_32,
            )
            val appValue = buildList {
                add(
                    if (install.primaryExeName.isNotBlank()) {
                        "${install.primaryExeName} ($archLabel)"
                    } else {
                        archLabel
                    },
                )
                if (install.hasSerialHelper) add(stringResource(R.string.step2_bin_serial_helper))
                if (install.hasHidHelper) add(stringResource(R.string.step2_bin_hid_helper))
            }.joinToString(" + ")

            StatusIndicatorRow(
                label = stringResource(R.string.home_status_software),
                value = appValue,
                tone = if (needs32BitWarning || needsWineMono) HealthTone.WARN else HealthTone.GOOD,
            )

            if (needs32BitWarning && install.bundledInstallerPath.isNotBlank()) {
                OutlinedButton(
                    onClick = onConvertTo32Bit,
                    enabled = canEditFiles,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                ) {
                    Text(stringResource(R.string.step2_switch_32bit))
                }
            }

            if (needsWineMono) {
                Text(
                    text = stringResource(R.string.home_mono_required_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Button(
                    onClick = onInstallWineMono,
                    enabled = canEditFiles,
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                ) {
                    Text(stringResource(R.string.settings_mono_install), maxLines = 1, softWrap = false)
                }
            }

            session.bootstrapProgress?.let { prog ->
                Text(
                    text = stringResource(R.string.status_setting_up, prog),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }

            if (CableDetector.shouldSuggestOptionalHelper(settings.launchMode, cables, install)) {
                Text(
                    text = stringResource(R.string.helper_optional_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedButton(
                    onClick = onPickLoaderExe,
                    enabled = canEditFiles,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                ) {
                    Text(stringResource(R.string.step2_add_helper_optional))
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = stringResource(R.string.settings_app_language),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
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
            }

            val firstCable = cables.firstOrNull()
            val cableTone = when {
                firstCable == null -> HealthTone.NEUTRAL
                needsUsbPerm -> HealthTone.WARN
                else -> HealthTone.GOOD
            }
            val displayCable = if (needsUsbPerm) {
                cables.firstOrNull { it.needsPermission } ?: firstCable
            } else {
                firstCable
            }
            val cableValue = when {
                displayCable == null -> stringResource(R.string.home_status_cable_none)
                needsUsbPerm -> "${displayCable.vidPidHex} (${stringResource(R.string.home_status_cable_perm)})"
                else -> "${displayCable.productName} (${displayCable.vidPidHex})"
            }

            StatusIndicatorRow(
                label = stringResource(R.string.home_status_cable),
                value = cableValue,
                tone = cableTone,
            )

            if (needsUsbPerm) {
                Button(
                    onClick = onGrantUsbPermission,
                    enabled = !session.isBusy && !isOperationBusy,
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                ) {
                    Text(stringResource(R.string.step3_allow_usb), maxLines = 1, softWrap = false)
                }
            }

            if (hasFtdi) {
                Text(
                    text = stringResource(R.string.step3_ftdi_plug_order),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            if (firstCable != null && OemDeviceHints.detect() == OemFamily.ONEPLUS_OPLUS) {
                Text(
                    text = stringResource(R.string.oem_oneplus_otg_tip),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }

    if (missingHelper != null) {
        val cable = missingHelper.detectedCable
        val helperMessage = when {
            cable != null && missingHelper.requiredMode == LaunchMode.SERIAL_HELPER -> {
                stringResource(R.string.helper_needed_cable_serial, cable.productName, cable.vidPidHex)
            }
            cable != null -> {
                stringResource(R.string.helper_needed_cable_hid, cable.productName, cable.vidPidHex)
            }
            missingHelper.requiredMode == LaunchMode.SERIAL_HELPER -> {
                stringResource(R.string.helper_needed_mode_serial)
            }
            else -> {
                stringResource(R.string.helper_needed_mode_hid)
            }
        }
        Card(
            shape = MaterialTheme.shapes.large,
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = stringResource(R.string.helper_needed_title),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = helperMessage,
                    style = MaterialTheme.typography.bodySmall,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Button(
                        onClick = onPickLoaderExe,
                        enabled = canEditFiles,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(stringResource(R.string.step2_add_helper))
                    }
                    if (settings.launchMode == LaunchMode.AUTO) {
                        OutlinedButton(
                            onClick = { onSelectMode(LaunchMode.DIRECT_EXE) },
                            enabled = !session.isBusy && !isOperationBusy,
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(stringResource(R.string.helper_use_direct))
                        }
                    }
                }
            }
        }
    }

    // Primary session controls
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (session.status == SessionStatus.RUNNING || session.status == SessionStatus.STARTING) {
            Button(
                onClick = onOpenDisplay,
                shape = RoundedCornerShape(28.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(56.dp),
            ) {
                Text(
                    text = stringResource(R.string.display_open_builtin),
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    softWrap = false,
                )
            }
            FilledTonalButton(
                onClick = onKill,
                shape = RoundedCornerShape(24.dp),
                colors = ButtonDefaults.filledTonalButtonColors(
                    containerColor = MaterialTheme.colorScheme.errorContainer,
                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp),
            ) {
                Text(stringResource(R.string.step4_stop), maxLines = 1, softWrap = false)
            }
        } else {
            Button(
                onClick = onLaunch,
                enabled = canLaunch,
                shape = RoundedCornerShape(28.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(56.dp),
            ) {
                Text(
                    text = stringResource(
                        if (session.status == SessionStatus.STOPPING) R.string.status_stopping else R.string.step4_launch,
                    ),
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    softWrap = false,
                )
            }
            val modeCaption = if (settings.launchMode == LaunchMode.AUTO) {
                stringResource(R.string.step3_auto_selected, stringResource(effectiveMode.titleRes()))
            } else {
                stringResource(settings.launchMode.titleRes())
            }
            Text(
                text = stringResource(R.string.home_active_mode_line, modeCaption),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
        }
    }

    // Compact launch mode selector card
    Card(
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                text = stringResource(R.string.step3_mode_title),
                style = MaterialTheme.typography.titleSmall,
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
                        enabled = !session.isBusy && !isOperationBusy,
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
}

@Composable
private fun SetupWorkflowView(
    session: SessionState,
    runtimeReady: Boolean,
    bootstrapping: Boolean,
    canEditFiles: Boolean,
    isOperationBusy: Boolean,
    needs32BitWarning: Boolean,
    onRefresh: () -> Unit,
    onBootstrapRuntime: () -> Unit,
    onPickInstallerExe: () -> Unit,
    onPickLoaderExe: () -> Unit,
    onConvertTo32Bit: () -> Unit,
) {
    val install = session.installSummary
    var showGuide by rememberSaveable { mutableStateOf(true) }

    Card(
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                Text(
                    text = stringResource(R.string.status_setup_needed),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = stringResource(R.string.setup_subtitle),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            IconButton(onClick = onRefresh, modifier = Modifier.size(34.dp)) {
                Icon(Icons.Filled.Refresh, contentDescription = stringResource(R.string.action_refresh))
            }
        }
    }

    if (session.status == SessionStatus.ERROR && session.statusMessage.isNotBlank()) {
        Text(
            text = session.statusMessage,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
        )
    }

    // Step 1: Runtime Engine
    Card(
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            StepHeader(
                title = stringResource(R.string.step1_title),
                badgeText = stringResource(if (runtimeReady) R.string.badge_done else R.string.badge_required),
                completed = runtimeReady,
            )
            Text(
                text = stringResource(R.string.step1_desc_bionic),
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
                    enabled = !session.isBusy && !bootstrapping && !isOperationBusy,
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
    Card(
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        modifier = Modifier.fillMaxWidth(),
    ) {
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
            Text(
                text = if (!runtimeReady) {
                    stringResource(R.string.step2_locked_hint)
                } else {
                    stringResource(R.string.step2_empty_hint)
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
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
                onClick = onPickLoaderExe,
                enabled = canEditFiles,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(R.string.step2_add_helper_optional))
            }
        }
    }

    // Collapsible Quick Guide (shown on Home only during first-time setup)
    Card(
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        modifier = Modifier.fillMaxWidth(),
    ) {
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
                    imageVector = if (showGuide) Icons.Filled.KeyboardArrowUp else Icons.Filled.KeyboardArrowDown,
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
                Text(
                    text = stringResource(R.string.guide_safety_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun StatusIndicatorRow(
    label: String,
    value: String,
    tone: HealthTone,
) {
    val dotColor = when (tone) {
        HealthTone.GOOD -> Color(0xFF4CAF50)
        HealthTone.WARN -> Color(0xFFFFB300)
        HealthTone.NEUTRAL -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f)
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.Start),
        verticalAlignment = Alignment.Top,
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(dotColor),
            )
            Text(
                text = label,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                softWrap = false,
            )
        }
        Text(
            text = value,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium,
            textAlign = TextAlign.End,
            color = if (tone == HealthTone.WARN) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
        )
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
