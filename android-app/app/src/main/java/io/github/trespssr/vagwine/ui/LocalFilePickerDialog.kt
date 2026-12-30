package io.github.trespssr.vagwine.ui

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import io.github.trespssr.vagwine.R
import io.github.trespssr.vagwine.core.LocalStoragePickerHelper
import io.github.trespssr.vagwine.core.StorageRoot
import java.io.File

enum class LocalPickerKind(
    val extensions: Set<String>?,
) {
    INSTALLER_EXE(extensions = setOf("exe", "msi", "zip", "7z")),
    EXTRA_INSTALLER(extensions = setOf("exe", "msi", "reg", "zip", "7z")),
    LOADER_EXE(extensions = setOf("exe", "zip", "7z")),
    RUNTIME_ARCHIVE(extensions = setOf("xz", "tar", "gz", "zst")),
    WALLPAPER_IMAGE(extensions = setOf("jpg", "jpeg", "png", "webp")),
}

private fun LocalPickerKind.titleRes(): Int = when (this) {
    LocalPickerKind.INSTALLER_EXE -> R.string.picker_title_installer
    LocalPickerKind.EXTRA_INSTALLER -> R.string.picker_title_extra_installer
    LocalPickerKind.LOADER_EXE -> R.string.picker_title_helper
    LocalPickerKind.RUNTIME_ARCHIVE -> R.string.picker_title_archive
    LocalPickerKind.WALLPAPER_IMAGE -> R.string.picker_title_wallpaper
}

@Composable
fun LocalFilePickerDialog(
    kind: LocalPickerKind,
    onFileSelected: (File) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current

    fun checkReadGranted(): Boolean = ContextCompat.checkSelfPermission(
        context,
        Manifest.permission.READ_EXTERNAL_STORAGE,
    ) == PackageManager.PERMISSION_GRANTED

    var hasStoragePerm by remember { mutableStateOf(checkReadGranted()) }
    var refreshTick by remember { mutableIntStateOf(0) }
    var showAllFiles by remember { mutableStateOf(false) }

    var roots by remember { mutableStateOf<List<StorageRoot>>(emptyList()) }
    var selectedRootIdx by rememberSaveable { mutableIntStateOf(0) }
    var currentDirPath by rememberSaveable { mutableStateOf<String?>(null) }
    val currentDir = currentDirPath?.let(::File)

    fun selectDefaultRoot(updatedRoots: List<StorageRoot>) {
        val idx = updatedRoots.indexOfFirst { it.label == "Downloads" }
            .takeIf { it >= 0 }
            ?: if (updatedRoots.isNotEmpty()) 0 else -1
        selectedRootIdx = idx.coerceAtLeast(0)
        currentDirPath = updatedRoots.getOrNull(selectedRootIdx)?.dir?.absolutePath
    }

    val permLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions(),
    ) { result ->
        val granted = result[Manifest.permission.READ_EXTERNAL_STORAGE] == true || checkReadGranted()
        hasStoragePerm = granted
        refreshTick++
    }

    LaunchedEffect(Unit) {
        if (!hasStoragePerm) {
            permLauncher.launch(
                arrayOf(
                    Manifest.permission.READ_EXTERNAL_STORAGE,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE,
                ),
            )
        }
    }

    LaunchedEffect(hasStoragePerm, refreshTick) {
        val discovered = withContext(Dispatchers.IO) {
            LocalStoragePickerHelper.discoverStorageRoots(context)
        }
        roots = discovered
        val cur = currentDirPath?.let(::File)
        if (cur == null || !cur.exists() || !cur.canRead()) {
            selectDefaultRoot(discovered)
        } else {
            val matchedIdx = discovered.indexOfFirst { r ->
                val curPath = runCatching { cur.canonicalPath }.getOrDefault(cur.absolutePath)
                val rootPath = runCatching { r.dir.canonicalPath }.getOrDefault(r.dir.absolutePath)
                curPath == rootPath || curPath.startsWith(rootPath + File.separator)
            }
            if (matchedIdx >= 0) selectedRootIdx = matchedIdx
        }
    }

    val activeRoot = roots.getOrNull(selectedRootIdx.coerceIn(0, (roots.size - 1).coerceAtLeast(0)))
    val activeDir = currentDir ?: activeRoot?.dir
    val canGoUp = remember(activeRoot, activeDir) {
        if (activeRoot == null || activeDir == null) {
            false
        } else {
            val rootCanon = runCatching { activeRoot.dir.canonicalPath }.getOrDefault(activeRoot.dir.absolutePath)
            val curCanon = runCatching { activeDir.canonicalPath }.getOrDefault(activeDir.absolutePath)
            curCanon != rootCanon && activeDir.parentFile != null
        }
    }

    var entries by remember { mutableStateOf<List<File>>(emptyList()) }

    LaunchedEffect(activeDir?.absolutePath, showAllFiles, kind, refreshTick) {
        val dir = activeDir
        if (dir == null) {
            entries = emptyList()
            return@LaunchedEffect
        }
        entries = withContext(Dispatchers.IO) {
            LocalStoragePickerHelper.listEntries(
                dir = dir,
                allowedExtensions = kind.extensions,
                showAllFiles = showAllFiles,
            )
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth(0.94f)
                .fillMaxHeight(0.88f),
            shape = MaterialTheme.shapes.extraLarge,
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 6.dp,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = stringResource(kind.titleRes()),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    IconButton(onClick = onDismiss) {
                        Icon(
                            imageVector = Icons.Filled.Close,
                            contentDescription = stringResource(R.string.files_close),
                        )
                    }
                }

                if (!hasStoragePerm) {
                    Card(
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.secondaryContainer,
                        ),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = stringResource(R.string.picker_storage_perm_hint),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                                modifier = Modifier
                                    .weight(1f)
                                    .padding(end = 8.dp),
                            )
                            OutlinedButton(
                                onClick = {
                                    permLauncher.launch(
                                        arrayOf(
                                            Manifest.permission.READ_EXTERNAL_STORAGE,
                                            Manifest.permission.WRITE_EXTERNAL_STORAGE,
                                        ),
                                    )
                                },
                            ) {
                                Text(
                                    text = stringResource(R.string.picker_grant_storage),
                                    maxLines = 1,
                                    softWrap = false,
                                )
                            }
                        }
                    }
                }

                if (roots.isNotEmpty()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        roots.forEachIndexed { idx, root ->
                            FilterChip(
                                selected = idx == selectedRootIdx,
                                onClick = {
                                    selectedRootIdx = idx
                                    currentDirPath = root.dir.absolutePath
                                    refreshTick++
                                },
                                label = { Text(root.label, maxLines = 1, softWrap = false) },
                            )
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(
                        enabled = canGoUp,
                        onClick = {
                            activeDir?.parentFile?.let { parent ->
                                currentDirPath = parent.absolutePath
                            }
                        },
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_arrow_upward),
                            contentDescription = stringResource(R.string.files_up),
                        )
                    }
                    Text(
                        text = activeDir?.absolutePath ?: "",
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (!kind.extensions.isNullOrEmpty()) {
                        FilterChip(
                            selected = showAllFiles,
                            onClick = { showAllFiles = !showAllFiles },
                            label = {
                                Text(
                                    text = stringResource(R.string.picker_all_files),
                                    maxLines = 1,
                                    softWrap = false,
                                )
                            },
                        )
                    }
                }

                HorizontalDivider()

                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                ) {
                    if (activeDir == null || entries.isEmpty()) {
                        Text(
                            text = stringResource(R.string.picker_empty_dir),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier
                                .align(Alignment.Center)
                                .padding(16.dp),
                        )
                    } else {
                        LazyColumn(
                            modifier = Modifier.fillMaxSize(),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            items(entries, key = { it.absolutePath }) { entry ->
                                val isDir = entry.isDirectory
                                val clickable = true
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .then(
                                            if (clickable) {
                                                Modifier.clickable {
                                                    if (isDir) {
                                                        currentDirPath = entry.absolutePath
                                                    } else {
                                                        onFileSelected(entry)
                                                    }
                                                }
                                            } else {
                                                Modifier
                                            },
                                        )
                                        .padding(horizontal = 8.dp, vertical = 10.dp),
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Icon(
                                        painter = painterResource(
                                            if (isDir) R.drawable.ic_folder else R.drawable.ic_file,
                                        ),
                                        contentDescription = null,
                                        tint = if (isDir) {
                                            MaterialTheme.colorScheme.primary
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        },
                                        modifier = Modifier.size(22.dp),
                                    )
                                    Text(
                                        text = entry.name,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = if (clickable) {
                                            MaterialTheme.colorScheme.onSurface
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        },
                                        modifier = Modifier.weight(1f),
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        text = if (isDir) {
                                            stringResource(R.string.files_dir_tag)
                                        } else {
                                            LocalStoragePickerHelper.formatFileSize(entry.length())
                                        },
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                HorizontalDivider(thickness = 0.5.dp)
                            }
                        }
                    }
                }
            }
        }
    }
}
