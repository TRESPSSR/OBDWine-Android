package io.github.trespssr.vagwine.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.github.trespssr.vagwine.R
import io.github.trespssr.vagwine.model.SessionState
import io.github.trespssr.vagwine.model.X11Preference

@Composable
fun DisplayScreen(
    session: SessionState,
    x11Preference: X11Preference,
    onOpenEmbeddedDisplay: () -> Unit,
    onOpenTermuxX11: () -> Unit,
    onStopSession: () -> Unit,
) {
    val useBuiltin = session.lorieLibraryAvailable && x11Preference != X11Preference.TERMUX_X11

    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.surfaceVariant)
                .padding(horizontal = 14.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = stringResource(
                    if (session.isBusy) R.string.display_header_running else R.string.display_header_idle,
                ),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Medium,
            )
            Button(
                onClick = onStopSession,
                enabled = session.isBusy,
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
            ) {
                Text(stringResource(R.string.display_stop), maxLines = 1, softWrap = false)
            }
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black)
                .padding(24.dp),
            contentAlignment = Alignment.Center,
        ) {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(20.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        text = stringResource(
                            if (session.isBusy) R.string.display_state_running else R.string.display_state_idle,
                        ),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        textAlign = TextAlign.Center,
                    )

                    Text(
                        text = stringResource(
                            when {
                                useBuiltin && session.isBusy -> R.string.display_builtin_active
                                useBuiltin -> R.string.display_builtin_idle
                                !session.termuxX11Installed -> R.string.display_hint_no_termux
                                session.isBusy -> R.string.display_hint_active
                                else -> R.string.display_hint_idle
                            },
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )

                    if (useBuiltin) {
                        Button(
                            onClick = onOpenEmbeddedDisplay,
                            enabled = session.isBusy,
                        ) {
                            Text(stringResource(R.string.display_open_builtin), maxLines = 1, softWrap = false)
                        }
                        if (session.termuxX11Installed) {
                            OutlinedButton(
                                onClick = onOpenTermuxX11,
                                enabled = session.isBusy,
                            ) {
                                Text(stringResource(R.string.display_open_termux_fallback), maxLines = 1, softWrap = false)
                            }
                        }
                    } else {
                        Button(
                            onClick = onOpenTermuxX11,
                            enabled = session.termuxX11Installed,
                        ) {
                            Text(stringResource(R.string.display_open_termux), maxLines = 1, softWrap = false)
                        }
                    }
                }
            }
        }
    }
}
