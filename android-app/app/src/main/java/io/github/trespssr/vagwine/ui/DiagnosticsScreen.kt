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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.trespssr.vagwine.R
import io.github.trespssr.vagwine.core.AppFilesBrowser
import io.github.trespssr.vagwine.core.BrowserFileEntry
import io.github.trespssr.vagwine.core.QuickFolder
import io.github.trespssr.vagwine.model.BannerSeverity
import io.github.trespssr.vagwine.model.SessionState
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DiagnosticsScreen(
    logLines: List<String>,
    session: SessionState,
    sandboxRoot: File,
    resolveQuickFolder: (QuickFolder) -> File,
    onRunProbe: () -> Unit,
    onShareLog: () -> Unit,
    onExportLog: () -> Unit,
    onClearLog: () -> Unit,
    onShareFile: (File) -> Unit,
    onSaveFile: (File) -> Unit,
    onDeleteFile: (File) -> Boolean,
) {
    var modeTab by remember { mutableIntStateOf(0) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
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
                logLines = logLines,
                session = session,
                onRunProbe = onRunProbe,
                onShareLog = onShareLog,
                onExportLog = onExportLog,
                onClearLog = onClearLog,
            )
        } else {
            FilesBrowserView(
                sandboxRoot = sandboxRoot,
                resolveQuickFolder = resolveQuickFolder,
                onShareFile = onShareFile,
                onSaveFile = onSaveFile,
                onDeleteFile = onDeleteFile,
            )
        }
    }
}

@Composable
private fun SessionLogView(
    logLines: List<String>,
    session: SessionState,
    onRunProbe: () -> Unit,
    onShareLog: () -> Unit,
    onExportLog: () -> Unit,
    onClearLog: () -> Unit,
) {
    val listState = rememberLazyListState()
    LaunchedEffect(logLines.size, logLines.lastOrNull()) {
        if (logLines.isNotEmpty()) {
            val lastVisible = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1
            val nearBottom = lastVisible < 0 || lastVisible >= logLines.lastIndex - 3
            if (nearBottom) {
                listState.scrollToItem(logLines.lastIndex)
            }
        }
    }

    val hasLogs = logLines.isNotEmpty()

    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Button(
                onClick = onRunProbe,
                enabled = !session.isBusy && session.nonRootRuntimeReady,
                modifier = Modifier.weight(1f),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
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

        if (session.probeStages.isNotEmpty()) {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                modifier = Modifier.fillMaxWidth(),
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

        session.diagnosticBanners.forEach { banner ->
            val bg = when (banner.severity) {
                BannerSeverity.ERROR -> MaterialTheme.colorScheme.errorContainer
                BannerSeverity.WARNING -> MaterialTheme.colorScheme.tertiaryContainer
                BannerSeverity.INFO -> MaterialTheme.colorScheme.secondaryContainer
            }
            Card(
                colors = CardDefaults.cardColors(containerColor = bg),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(10.dp)) {
                    Text(banner.title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    Text(banner.detail, style = MaterialTheme.typography.bodySmall)
                }
            }
        }

        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxSize()
                .background(
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    shape = RoundedCornerShape(10.dp),
                )
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            if (logLines.isEmpty()) {
                item {
                    Text(
                        text = stringResource(R.string.diag_empty_logs),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                items(logLines) { line ->
                    Text(
                        text = line,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.sp,
                        lineHeight = 16.sp,
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FilesBrowserView(
    sandboxRoot: File,
    resolveQuickFolder: (QuickFolder) -> File,
    onShareFile: (File) -> Unit,
    onSaveFile: (File) -> Unit,
    onDeleteFile: (File) -> Boolean,
) {
    var selectedQuick by remember { mutableStateOf<QuickFolder?>(QuickFolder.VCDS_LOGS) }
    var currentDir by remember { mutableStateOf(resolveQuickFolder(QuickFolder.VCDS_LOGS)) }
    var refreshNonce by remember { mutableIntStateOf(0) }
    var viewingFile by remember { mutableStateOf<File?>(null) }
    var deletingFile by remember { mutableStateOf<File?>(null) }

    val entries = remember(currentDir.absolutePath, refreshNonce) {
        AppFilesBrowser.listDirectory(currentDir, sandboxRoot)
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
                        selectedQuick = folder
                        currentDir = resolveQuickFolder(folder)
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
                text = AppFilesBrowser.relativePathLabel(currentDir, sandboxRoot),
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            OutlinedButton(
                onClick = {
                    val parent = currentDir.parentFile
                    if (parent != null && AppFilesBrowser.canNavigateUp(currentDir, sandboxRoot)) {
                        selectedQuick = null
                        currentDir = parent
                        refreshNonce++
                    }
                },
                enabled = AppFilesBrowser.canNavigateUp(currentDir, sandboxRoot),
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

        if (!currentDir.isDirectory) {
            Text(
                text = stringResource(R.string.files_folder_missing, currentDir.name),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(vertical = 12.dp),
            )
        } else if (entries.isEmpty()) {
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
                items(entries, key = { it.file.absolutePath }) { entry ->
                    FileEntryRow(
                        entry = entry,
                        formattedDate = dateFmt.format(Date(entry.lastModifiedMs)),
                        onOpen = {
                            if (entry.isDirectory) {
                                selectedQuick = null
                                currentDir = entry.file
                                refreshNonce++
                            } else if (entry.isViewableText) {
                                viewingFile = entry.file
                            } else {
                                onShareFile(entry.file)
                            }
                        },
                        onShare = { onShareFile(entry.file) },
                        onSave = { onSaveFile(entry.file) },
                        onDelete = { deletingFile = entry.file },
                    )
                }
            }
        }
    }

    viewingFile?.let { file ->
        val (text, truncated) = remember(file.absolutePath, refreshNonce) {
            AppFilesBrowser.readTextSmart(file)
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
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (truncated) {
                        Text(
                            text = stringResource(R.string.files_truncated_notice),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.tertiary,
                        )
                    }
                    Text(
                        text = text.ifEmpty { stringResource(R.string.files_empty_text) },
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        lineHeight = 15.sp,
                        modifier = Modifier
                            .heightIn(max = 360.dp)
                            .verticalScroll(rememberScrollState()),
                    )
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
                    onClick = {
                        onDeleteFile(target)
                        deletingFile = null
                        refreshNonce++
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

@Composable
private fun FileEntryRow(
    entry: BrowserFileEntry,
    formattedDate: String,
    onOpen: () -> Unit,
    onShare: () -> Unit,
    onSave: () -> Unit,
    onDelete: () -> Unit,
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onOpen),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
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
                    maxLines = 1,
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
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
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
