package io.github.trespssr.vagwine.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.trespssr.vagwine.model.BannerSeverity
import io.github.trespssr.vagwine.model.SessionState

@Composable
fun DiagnosticsScreen(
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
            Button(
                onClick = onRunProbe,
                enabled = !session.isBusy,
                modifier = Modifier.weight(1f),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
            ) {
                Text("Run Check", maxLines = 1, softWrap = false)
            }
            OutlinedButton(
                onClick = onShareLog,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
            ) {
                Text("Share", maxLines = 1, softWrap = false)
            }
            OutlinedButton(
                onClick = onExportLog,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
            ) {
                Text("Save", maxLines = 1, softWrap = false)
            }
            OutlinedButton(
                onClick = onClearLog,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
            ) {
                Text("Clear", maxLines = 1, softWrap = false)
            }
        }

        if (session.probeStages.isNotEmpty()) {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(
                        text = "System Check",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    session.probeStages.forEach { st ->
                        val mark = if (st.passed) "PASS" else "FAIL"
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
                        text = "No logs yet. Tap Run Check to test your setup, or tap Launch on Home.",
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
