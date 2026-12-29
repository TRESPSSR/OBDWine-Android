package io.github.trespssr.vagwine.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.trespssr.vagwine.R
import io.github.trespssr.vagwine.core.AppFilesBrowser
import io.github.trespssr.vagwine.core.BrowserFileEntry
import io.github.trespssr.vagwine.core.LogRepository
import io.github.trespssr.vagwine.core.QuickFolder
import io.github.trespssr.vagwine.core.WineRuntimeUtils
import io.github.trespssr.vagwine.model.BannerSeverity
import io.github.trespssr.vagwine.model.DiagnosticPreset
import io.github.trespssr.vagwine.model.SessionState
import io.github.trespssr.vagwine.model.SessionStatus
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DiagnosticsScreen(
    session: SessionState,
    diagnosticPreset: DiagnosticPreset,
    sandboxRoot: File,
    resolveQuickFolder: (QuickFolder) -> File,
    onSelectDiagnosticPreset: (DiagnosticPreset) -> Unit,
    onRunProbe: () -> Unit,
    onShareLog: () -> Unit,
    onExportLog: () -> Unit,
    onClearLog: () -> Unit,
    onShareFile: (File) -> Unit,
    onSaveFile: (File) -> Unit,
    onDeleteFile: (File) -> Boolean,
    onSelectTargetExe: (String) -> Unit,
    isOperationBusy: Boolean = false,
) {
    var modeTab by rememberSaveable { mutableIntStateOf(0) }
    val isLandscape = LocalConfiguration.current.screenWidthDp > LocalConfiguration.current.screenHeightDp

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = if (isLandscape) 12.dp else 16.dp, vertical = if (isLandscape) 8.dp else 16.dp),
        verticalArrangement = Arrangement.spacedBy(if (isLandscape) 6.dp else 10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            FilterChip(
                selected = modeTab == 0,
                onClick = { modeTab = 0 },
                label = { Text(stringResource(R.string.diag_tab_logs), maxLines = 1, softWrap = false) },
            )
            FilterChip(
                selected = modeTab == 1,
                onClick = { modeTab = 1 },
                label = { Text(stringResource(R.string.diag_tab_files), maxLines = 1, softWrap = false) },
            )
        }

        if (modeTab == 0) {
            SessionLogView(
                session = session,
                diagnosticPreset = diagnosticPreset,
                isLandscape = isLandscape,
                onSelectDiagnosticPreset = onSelectDiagnosticPreset,
                onRunProbe = onRunProbe,
                onShareLog = onShareLog,
                onExportLog = onExportLog,
                onClearLog = onClearLog,
                isOperationBusy = isOperationBusy,
            )
        } else {
            FilesBrowserView(
                sandboxRoot = sandboxRoot,
                resolveQuickFolder = resolveQuickFolder,
                primaryExePath = session.installSummary.primaryExePath,
                isOperationBusy = session.isBusy || session.bootstrapProgress != null || isOperationBusy,
                onShareFile = onShareFile,
                onSaveFile = onSaveFile,
                onDeleteFile = onDeleteFile,
                onSelectTargetExe = onSelectTargetExe,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SessionLogView(
    session: SessionState,
    diagnosticPreset: DiagnosticPreset,
    isLandscape: Boolean,
    onSelectDiagnosticPreset: (DiagnosticPreset) -> Unit,
    onRunProbe: () -> Unit,
    onShareLog: () -> Unit,
    onExportLog: () -> Unit,
    onClearLog: () -> Unit,
    isOperationBusy: Boolean = false,
) {
    val logEntries by LogRepository.entries.collectAsState()
    LaunchedEffect(Unit) {
        LogRepository.syncUiSnapshot()
    }
    val listState = rememberLazyListState()
    val headerItems = (if (session.probeStages.isNotEmpty()) 1 else 0) + session.diagnosticBanners.size
    LaunchedEffect(headerItems, logEntries.lastOrNull()?.id) {
        if (logEntries.isNotEmpty()) {
            val lastVisible = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1
            val totalLastIdx = headerItems + logEntries.lastIndex
            val nearBottom = lastVisible < 0 || lastVisible >= totalLastIdx - 3
            if (nearBottom) {
                listState.scrollToItem(totalLastIdx)
            }
        }
    }

    val hasLogs = logEntries.isNotEmpty()

    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Button(
                onClick = onRunProbe,
                enabled = !session.isBusy && session.nonRootRuntimeReady && session.bootstrapProgress == null && !isOperationBusy,
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
            ) {
                Text(stringResource(R.string.diag_run_check), maxLines = 1, softWrap = false)
            }
            OutlinedButton(
                onClick = onShareLog,
                enabled = hasLogs,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
            ) {
                Text(stringResource(R.string.diag_share), maxLines = 1, softWrap = false)
            }
            OutlinedButton(
                onClick = onExportLog,
                enabled = hasLogs,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
            ) {
                Text(stringResource(R.string.diag_save), maxLines = 1, softWrap = false)
            }
            OutlinedButton(
                onClick = onClearLog,
                enabled = hasLogs,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
            ) {
                Text(stringResource(R.string.diag_clear), maxLines = 1, softWrap = false)
            }
        }

        Card(
            shape = MaterialTheme.shapes.medium,
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = if (isLandscape) 6.dp else 10.dp),
                verticalArrangement = Arrangement.spacedBy(if (isLandscape) 2.dp else 4.dp),
            ) {
                Text(
                    text = stringResource(R.string.settings_log_level),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Medium,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    DiagnosticPreset.entries.forEach { preset ->
                        FilterChip(
                            selected = diagnosticPreset == preset,
                            enabled = !session.isBusy && !isOperationBusy,
                            onClick = { onSelectDiagnosticPreset(preset) },
                            label = { Text(stringResource(preset.labelRes()), maxLines = 1, softWrap = false) },
                        )
                    }
                }
                if (!isLandscape) {
                    Text(
                        text = stringResource(diagnosticPreset.descriptionRes()),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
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

        LazyColumn(
            state = listState,
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .background(
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    shape = MaterialTheme.shapes.medium,
                )
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (session.probeStages.isNotEmpty()) {
                item(key = "probe_stages") {
                    Card(
                        shape = MaterialTheme.shapes.medium,
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                        modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp),
                    ) {
                        Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Text(
                                text = stringResource(R.string.diag_probe_title),
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                            )
                            session.probeStages.forEach { st ->
                                val mark = stringResource(
                                    if (st.passed) R.string.diag_probe_pass else R.string.diag_probe_fail,
                                )
                                Text(
                                    text = "${st.stage}. [$mark] ${st.name}: ${st.detail}",
                                    style = MaterialTheme.typography.bodySmall,
                                    fontFamily = FontFamily.Monospace,
                                )
                            }
                        }
                    }
                }
            }

            items(session.diagnosticBanners) { banner ->
                val bg = when (banner.severity) {
                    BannerSeverity.ERROR -> MaterialTheme.colorScheme.errorContainer
                    BannerSeverity.WARNING -> MaterialTheme.colorScheme.tertiaryContainer
                    BannerSeverity.INFO -> MaterialTheme.colorScheme.secondaryContainer
                }
                Card(
                    shape = MaterialTheme.shapes.medium,
                    colors = CardDefaults.cardColors(containerColor = bg),
                    modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp),
                ) {
                    Column(modifier = Modifier.padding(10.dp)) {
                        Text(banner.title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                        Text(banner.detail, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }

            if (logEntries.isEmpty()) {
                item(key = "empty_logs") {
                    Text(
                        text = stringResource(R.string.diag_empty_logs),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                items(logEntries, key = { it.id }) { entry ->
                    Text(
                        text = entry.text,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.sp,
                        lineHeight = 16.sp,
                    )
                }
            }
        }
    }
}

private data class BrowserDirState(
    val dir: File? = null,
    val label: String = "/",
    val canUp: Boolean = false,
    val exists: Boolean = false,
    val entries: List<BrowserFileEntry> = emptyList(),
    val loading: Boolean = true,
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FilesBrowserView(
    sandboxRoot: File,
    resolveQuickFolder: (QuickFolder) -> File,
    primaryExePath: String,
    isOperationBusy: Boolean,
    onShareFile: (File) -> Unit,
    onSaveFile: (File) -> Unit,
    onDeleteFile: (File) -> Boolean,
    onSelectTargetExe: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var selectedQuickId by rememberSaveable { mutableStateOf<String?>(QuickFolder.VCDS_LOGS.id) }
    var currentDirPath by rememberSaveable { mutableStateOf<String?>(null) }
    val selectedQuick = selectedQuickId?.let { id -> QuickFolder.entries.firstOrNull { it.id == id } }
    val currentDir = currentDirPath?.let(::File)
    var refreshNonce by remember { mutableIntStateOf(0) }
    var dirState by remember { mutableStateOf(BrowserDirState()) }
    var viewingFile by remember { mutableStateOf<File?>(null) }
    var deletingFile by remember { mutableStateOf<File?>(null) }

    LaunchedEffect(selectedQuickId, currentDirPath, refreshNonce) {
        dirState = dirState.copy(loading = true)
        val loaded = withContext(Dispatchers.IO) {
            val targetDir = currentDir ?: resolveQuickFolder(selectedQuick ?: QuickFolder.VCDS_LOGS)
            val exists = targetDir.isDirectory
            val label = AppFilesBrowser.relativePathLabel(targetDir, sandboxRoot)
            val canUp = AppFilesBrowser.canNavigateUp(targetDir, sandboxRoot)
            val items = if (exists) AppFilesBrowser.listDirectory(targetDir, sandboxRoot) else emptyList()
            BrowserDirState(
                dir = targetDir,
                label = label,
                canUp = canUp,
                exists = exists,
                entries = items,
                loading = false,
            )
        }
        dirState = loaded
    }

    val quickFolders = remember {
        listOf(
            QuickFolder.VCDS_LOGS to R.string.files_folder_logs,
            QuickFolder.VCDS_DEBUG to R.string.files_folder_debug,
            QuickFolder.VCDS_SCANS to R.string.files_folder_scans,
            QuickFolder.VCDS_ROOT to R.string.files_folder_app,
            QuickFolder.DRIVE_C to R.string.files_folder_drive_c,
            QuickFolder.SESSION_LOGS to R.string.files_folder_session_logs,
        )
    }

    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            quickFolders.forEach { (folder, labelRes) ->
                FilterChip(
                    selected = selectedQuick == folder,
                    onClick = {
                        selectedQuickId = folder.id
                        currentDirPath = null
                        refreshNonce++
                    },
                    label = { Text(stringResource(labelRes), maxLines = 1, softWrap = false) },
                )
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = dirState.label,
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            OutlinedButton(
                onClick = {
                    val parent = dirState.dir?.parentFile
                    if (parent != null && dirState.canUp) {
                        selectedQuickId = null
                        currentDirPath = parent.absolutePath
                        refreshNonce++
                    }
                },
                enabled = dirState.canUp && !dirState.loading,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
            ) {
                Text(stringResource(R.string.files_up), maxLines = 1, softWrap = false)
            }
            OutlinedButton(
                onClick = { refreshNonce++ },
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
            ) {
                Text(stringResource(R.string.action_refresh), maxLines = 1, softWrap = false)
            }
        }

        HorizontalDivider()

        if (dirState.loading) {
            Text(
                text = stringResource(R.string.files_loading),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(vertical = 12.dp),
            )
        } else if (!dirState.exists) {
            Text(
                text = stringResource(R.string.files_folder_missing, dirState.dir?.name.orEmpty()),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(vertical = 12.dp),
            )
        } else if (dirState.entries.isEmpty()) {
            Text(
                text = stringResource(R.string.files_folder_empty),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(vertical = 12.dp),
            )
        } else {
            val dateFmt = remember { SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US) }
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                items(dirState.entries, key = { it.file.absolutePath }) { entry ->
                    val lowerPath = entry.file.absolutePath.replace('\\', '/').lowercase(Locale.ROOT)
                    val ext = entry.file.extension.lowercase(Locale.ROOT)
                    val isActiveExe = !entry.isDirectory && primaryExePath.isNotBlank() && (
                        entry.file.absolutePath == primaryExePath ||
                            runCatching { entry.file.canonicalPath == File(primaryExePath).canonicalPath }.getOrDefault(false)
                        )
                    val canSetAsLaunchApp = !entry.isDirectory &&
                        (ext == "exe" || ext == "exel") &&
                        lowerPath.contains("/wine-prefix/drive_c/") &&
                        !lowerPath.contains("/wine-prefix/drive_c/windows/") &&
                        !WineRuntimeUtils.isHelperExeName(entry.name) &&
                        !WineRuntimeUtils.isExcludedFromAppDiscovery(entry.name)
                    FileEntryRow(
                        entry = entry,
                        formattedDate = dateFmt.format(Date(entry.lastModifiedMs)),
                        canSetAsLaunchApp = canSetAsLaunchApp,
                        isActiveExe = isActiveExe,
                        isOperationBusy = isOperationBusy,
                        onOpen = {
                            if (entry.isDirectory) {
                                selectedQuickId = null
                                currentDirPath = entry.file.absolutePath
                                refreshNonce++
                            } else if (entry.isViewableText) {
                                viewingFile = entry.file
                            } else {
                                onShareFile(entry.file)
                            }
                        },
                        onSetLaunchApp = { onSelectTargetExe(entry.file.absolutePath) },
                        onShare = { onShareFile(entry.file) },
                        onSave = { onSaveFile(entry.file) },
                        onDelete = { deletingFile = entry.file },
                    )
                }
            }
        }
    }

    viewingFile?.let { file ->
        var previewLoading by remember(file.absolutePath, refreshNonce) { mutableStateOf(true) }
        var previewText by remember(file.absolutePath, refreshNonce) { mutableStateOf("") }
        var previewTruncated by remember(file.absolutePath, refreshNonce) { mutableStateOf(false) }
        LaunchedEffect(file.absolutePath, refreshNonce) {
            previewLoading = true
            val (decoded, trunc) = withContext(Dispatchers.IO) {
                AppFilesBrowser.readTextSmart(file, sandboxRoot = sandboxRoot)
            }
            previewText = decoded
            previewTruncated = trunc
            previewLoading = false
        }
        AlertDialog(
            onDismissRequest = { viewingFile = null },
            title = {
                Text(
                    text = file.name,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            },
            text = {
                if (previewLoading) {
                    Text(
                        text = stringResource(R.string.files_loading),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (previewTruncated) {
                            Text(
                                text = stringResource(R.string.files_truncated_notice),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.tertiary,
                            )
                        }
                        Text(
                            text = previewText.ifEmpty { stringResource(R.string.files_empty_text) },
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            lineHeight = 15.sp,
                            modifier = Modifier
                                .heightIn(max = 360.dp)
                                .verticalScroll(rememberScrollState()),
                        )
                    }
                }
            },
            confirmButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = { onSaveFile(file) }) {
                        Text(stringResource(R.string.diag_save))
                    }
                    TextButton(onClick = { onShareFile(file) }) {
                        Text(stringResource(R.string.diag_share))
                    }
                    TextButton(onClick = { viewingFile = null }) {
                        Text(stringResource(R.string.files_close))
                    }
                }
            },
        )
    }

    deletingFile?.let { target ->
        AlertDialog(
            onDismissRequest = { deletingFile = null },
            title = { Text(stringResource(R.string.files_delete_title)) },
            text = { Text(stringResource(R.string.files_delete_confirm, target.name)) },
            confirmButton = {
                TextButton(
                    enabled = !isOperationBusy,
                    onClick = {
                        scope.launch {
                            withContext(Dispatchers.IO) { onDeleteFile(target) }
                            deletingFile = null
                            refreshNonce++
                        }
                    },
                ) {
                    Text(stringResource(R.string.files_delete))
                }
            },
            dismissButton = {
                TextButton(onClick = { deletingFile = null }) {
                    Text(stringResource(R.string.files_close))
                }
            },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FileEntryRow(
    entry: BrowserFileEntry,
    formattedDate: String,
    canSetAsLaunchApp: Boolean,
    isActiveExe: Boolean,
    isOperationBusy: Boolean,
    onOpen: () -> Unit,
    onSetLaunchApp: () -> Unit,
    onShare: () -> Unit,
    onSave: () -> Unit,
    onDelete: () -> Unit,
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onOpen),
        shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.cardColors(
            containerColor = if (isActiveExe) {
                MaterialTheme.colorScheme.secondaryContainer
            } else {
                MaterialTheme.colorScheme.surfaceContainerLow
            },
        ),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = if (entry.isDirectory) "${entry.name}/" else entry.name,
                    modifier = Modifier.weight(1f).padding(end = 8.dp),
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = if (entry.isDirectory) FontWeight.SemiBold else FontWeight.Medium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = if (entry.isDirectory) {
                        stringResource(R.string.files_dir_tag)
                    } else {
                        "${AppFilesBrowser.formatFileSize(entry.sizeBytes)} • $formattedDate"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
            if (!entry.isDirectory) {
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (canSetAsLaunchApp) {
                        OutlinedButton(
                            onClick = onSetLaunchApp,
                            enabled = !isOperationBusy && !isActiveExe,
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        ) {
                            Text(stringResource(R.string.files_set_launch_app), maxLines = 1, softWrap = false)
                        }
                    }
                    if (entry.isViewableText) {
                        OutlinedButton(
                            onClick = onOpen,
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        ) {
                            Text(stringResource(R.string.files_view), maxLines = 1, softWrap = false)
                        }
                    }
                    OutlinedButton(
                        onClick = onShare,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                    ) {
                        Text(stringResource(R.string.diag_share), maxLines = 1, softWrap = false)
                    }
                    OutlinedButton(
                        onClick = onSave,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                    ) {
                        Text(stringResource(R.string.diag_save), maxLines = 1, softWrap = false)
                    }
                    if (entry.canDelete) {
                        TextButton(
                            onClick = onDelete,
                            enabled = !isOperationBusy,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.files_delete),
                                color = MaterialTheme.colorScheme.error,
                                maxLines = 1,
                                softWrap = false,
                            )
                        }
                    }
                }
            }
        }
    }
}
