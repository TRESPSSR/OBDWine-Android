package io.github.trespssr.vagwine.ui

import android.app.LocaleManager
import android.os.Build
import android.os.LocaleList
import androidx.annotation.RequiresApi
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.trespssr.vagwine.R

@Composable
internal fun InterfaceLanguageCard(canChange: Boolean) {
    Card(
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = stringResource(R.string.ui_language_title),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                LanguageChoices(canChange)
                Text(
                    text = stringResource(if (canChange) R.string.ui_language_hint else R.string.ui_language_busy),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                Text(
                    text = stringResource(R.string.ui_language_legacy),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LanguageChoices(canChange: Boolean) {
    val context = LocalContext.current
    val localeManager = context.getSystemService(LocaleManager::class.java) ?: return
    val current = localeManager.applicationLocales
    val selected = if (current.isEmpty) "" else current[0]?.language.orEmpty()
    val options = listOf(
        "" to R.string.ui_language_system,
        "en" to R.string.ui_language_english,
        "fr" to R.string.ui_language_french,
        "ru" to R.string.ui_language_russian,
    )
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        options.forEach { (tag, label) ->
            FilterChip(
                selected = selected == tag,
                enabled = canChange,
                onClick = {
                    if (canChange && selected != tag) {
                        localeManager.applicationLocales = LocaleList.forLanguageTags(tag)
                    }
                },
                label = { Text(stringResource(label)) },
            )
        }
    }
}
